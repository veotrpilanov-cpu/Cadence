package com.example.ai

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Process
import android.util.Log
import com.example.data.ExpressivenessLevel
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.ProsodySegmentEntity
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.WaveData
import com.k2fsa.sherpa.onnx.WaveReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "KokoroTtsEngine"

/**
 * Pure Kotlin helper for deciding what offline narration path to use when cloud AI is unavailable
 * or when the user chooses offline narration mode.
 */
enum class OfflineFallbackChoice {
    KOKORO_NEURAL,
    ANDROID_TTS,
    PAUSE_NO_FALLBACK
}

object FallbackPolicy {
    fun chooseWhenAiUnavailable(
        kokoroReady: Boolean,
        allowAndroidTtsFallback: Boolean
    ): OfflineFallbackChoice = when {
        kokoroReady -> OfflineFallbackChoice.KOKORO_NEURAL
        allowAndroidTtsFallback -> OfflineFallbackChoice.ANDROID_TTS
        else -> OfflineFallbackChoice.PAUSE_NO_FALLBACK
    }

    fun chooseForOfflineMode(
        kokoroReady: Boolean,
        allowAndroidTtsFallback: Boolean
    ): OfflineFallbackChoice = when {
        kokoroReady -> OfflineFallbackChoice.KOKORO_NEURAL
        allowAndroidTtsFallback -> OfflineFallbackChoice.ANDROID_TTS
        else -> OfflineFallbackChoice.PAUSE_NO_FALLBACK
    }
}

/**
 * Unified on-device neural TTS engine powered by sherpa-onnx.
 * Supports Kokoro-82M (INT8), Kyutai Pocket TTS (INT8, bundled reference clips),
 * and Kitten TTS Nano (FP16) — running 100% offline once downloaded.
 */
class KokoroTtsEngine {

    companion object {
        val shared: KokoroTtsEngine by lazy { KokoroTtsEngine() }

        /**
         * Caps Kyutai Pocket TTS reference audio length to avoid slow conditioning & extra JNI copies.
         */
        const val POCKET_MAX_REF_AUDIO_SECONDS = 10.0f

        /**
         * Pocket TTS uses Lagrangian Self-Distillation (LSD) flow-matching heads designed for
         * low step counts; 3 steps cuts mobile synthesis time ~40% vs 5 while preserving voice timbre.
         */
        const val POCKET_DEFAULT_NUM_STEPS = 3

        fun trimReferenceAudio(
            samples: FloatArray,
            sampleRate: Int,
            maxSeconds: Float = POCKET_MAX_REF_AUDIO_SECONDS
        ): FloatArray {
            if (samples.isEmpty() || sampleRate <= 0 || maxSeconds <= 0f) return samples
            val maxSamples = (sampleRate.toFloat() * maxSeconds).toInt().coerceAtLeast(1)
            return if (samples.size <= maxSamples) samples else samples.copyOf(maxSamples)
        }

        /**
         * Converts normalized float PCM samples (-1.0f..1.0f) into little-endian signed 16-bit PCM
         * without allocating intermediate ByteBuffer wrappers.
         */
        fun floatSamplesToPcm16(samples: FloatArray): ByteArray =
            StreamingPcmJitterBuffer.encodeFloatToPcm16(samples)

        fun computeEffectiveSpeed(
            prosody: ProsodySegmentEntity?,
            baseSpeed: Float,
            expressiveness: ExpressivenessLevel
        ): Float {
            val prosodyRate = prosody?.rateMultiplier ?: 1.0f
            val intensity = expressiveness.intensityFactor
            return ((1.0f + (prosodyRate - 1.0f) * intensity * 0.65f) * baseSpeed)
                .coerceIn(0.65f, 1.9f)
        }

        /**
         * Avoids spanning ONNX Runtime barrier-synced threads onto slow LITTLE cores on
         * big.LITTLE ARM64 phones, where 6+ threads often run 2-3x slower than 2-4 threads.
         */
        fun computeOptimalThreads(availableCores: Int): Int = when {
            availableCores >= 6 -> 4
            availableCores >= 4 -> 3
            else -> 2
        }

        /**
         * Keeps Pocket TTS off slow LITTLE cores on budget/4 GB phones (2 threads) and uses
         * up to 3 threads on higher-spec 6+ core devices.
         */
        fun computeOptimalThreadsFor(
            engine: OfflineNeuralEngine,
            availableCores: Int,
            deviceProfile: DevicePerformanceProfile? = null
        ): Int = when (engine) {
            OfflineNeuralEngine.POCKET -> deviceProfile?.pocketThreads ?: if (availableCores >= 6) 3 else 2
            OfflineNeuralEngine.KITTEN -> computeOptimalThreads(availableCores).coerceAtMost(
                if (deviceProfile?.tier == DevicePerformanceTier.LOW_SPEC) 2 else 4
            )
            OfflineNeuralEngine.KOKORO -> computeOptimalThreads(availableCores).coerceAtMost(
                if (deviceProfile?.tier == DevicePerformanceTier.LOW_SPEC) 3 else 4
            )
        }

        private const val MAX_REF_WAVE_CACHE_ENTRIES = 2
    }

    private val mutex = Mutex()
    private val foregroundWaiting = AtomicInteger(0)
    private val liveParagraphActive = AtomicInteger(0)
    private val livePrefetchWaiting = AtomicInteger(0)
    private val rtfController = AdaptivePocketRtfController()

    @Volatile
    private var cachedDeviceProfile: DevicePerformanceProfile? = null

    @Volatile
    var lastErrorMessage: String? = null
        private set

    @Volatile
    var lastActivePocketSteps: Int = POCKET_DEFAULT_NUM_STEPS
        private set

    private var offlineTts: OfflineTts? = null
    private var loadedEngine: OfflineNeuralEngine? = null
    private var loadedModelPath: String? = null
    private var loadedLexiconKey: String? = null
    private var loadedThreads: Int = 0
    private var loadedVoiceCacheCapacity: Int = 0
    private val pocketRefWaveCache = LinkedHashMap<String, WaveData>(4, 0.75f, true)

    fun deviceProfileFor(context: Context): DevicePerformanceProfile {
        cachedDeviceProfile?.let { return it }
        return DevicePerformanceProfile.detect(context).also { detected ->
            cachedDeviceProfile = detected
            Log.i(
                TAG,
                "Detected ${detected.tier.label} device profile: threads=${detected.pocketThreads}, " +
                    "steps=${detected.pocketInitialNumSteps}, refMax=${detected.pocketMaxRefAudioSeconds}s, " +
                    "cache=${detected.prefetchCacheMaxBytes / (1024 * 1024)}MB"
            )
        }
    }

    fun currentPocketRtf(): Float? = rtfController.currentSmoothedRtf()

    fun currentPocketDiagnostics(context: Context, profile: PocketSpeedProfile): String {
        val device = deviceProfileFor(context)
        val steps = rtfController.resolveSteps(profile, device, isForeground = true)
        val rtfText = rtfController.currentSmoothedRtf()?.let { " · RTF ${"%.2f".format(it)}" } ?: ""
        return "${device.tier.label} · ${device.pocketThreads} threads · $steps ${if (steps == 1) "step" else "steps"}$rtfText"
    }

    /**
     * Releases caches/native weights safely under OS memory pressure (vital on <=4 GB RAM phones).
     */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int, isPlaybackPaused: Boolean) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            synchronized(pocketRefWaveCache) {
                pocketRefWaveCache.clear()
            }
        }
        if (isPlaybackPaused && (
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                )
        ) {
            if (mutex.tryLock()) {
                try {
                    Log.i(TAG, "Releasing idle OfflineTts on memory trim level=$level")
                    release()
                } finally {
                    mutex.unlock()
                }
            }
        }
    }

    val hasForegroundWaiter: Boolean
        get() = foregroundWaiting.get() > 0 || liveParagraphActive.get() > 0

    /** True when live playback, an active cold paragraph, or live look-ahead prefetch needs CPU. */
    val isLiveNarrationBusy: Boolean
        get() = foregroundWaiting.get() > 0 || liveParagraphActive.get() > 0 || livePrefetchWaiting.get() > 0

    /**
     * Holds priority across an entire multi-sentence paragraph so background chapter rendering
     * never steals the inference mutex between sentences.
     */
    fun markLiveParagraphActive(active: Boolean) {
        if (active) liveParagraphActive.incrementAndGet()
        else liveParagraphActive.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun markLivePrefetchActive(active: Boolean) {
        if (active) livePrefetchWaiting.incrementAndGet()
        else livePrefetchWaiting.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    /**
     * Pre-loads the active ONNX model in the background so the first tap on Play starts quickly.
     */
    suspend fun warmUpIfReady(
        context: Context,
        engine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
        kokoroVoice: KokoroVoicePersona = KokoroVoicePersona.HEART
    ) = withContext(Dispatchers.Default) {
        val deviceProfile = deviceProfileFor(context)
        if (!deviceProfile.allowEagerModelWarmup) return@withContext
        val dir = OfflineModelRegistry.modelDirFor(context, engine)
        if (!OfflineModelRegistry.isEngineReady(context, engine)) return@withContext
        mutex.withLock {
            runCatching { getOrInitLocked(engine, dir, isBritish = kokoroVoice.isBritish, deviceProfile = deviceProfile) }
                .onFailure { Log.w(TAG, "${engine.displayName} warm-up skipped: ${it.message}") }
        }
    }

    private suspend fun ensureEngineReadyOrUpgrade(
        context: Context,
        engine: OfflineNeuralEngine
    ): Result<File> {
        val dir = OfflineModelRegistry.modelDirFor(context, engine)
        if (OfflineModelRegistry.isEngineReady(context, engine)) {
            return Result.success(dir)
        }
        if (engine == OfflineNeuralEngine.KITTEN && KittenModelManager.hasBaseFilesReady(context)) {
            val upgrade = KittenModelManager.ensureLexiconReady(context)
            if (upgrade.isSuccess && OfflineModelRegistry.isEngineReady(context, engine)) {
                return Result.success(dir)
            }
            val msg = upgrade.exceptionOrNull()?.localizedMessage
                ?: "Kitten TTS requires lexicon-en-us.txt. Open Settings to finish downloading it."
            lastErrorMessage = msg
            return Result.failure(IllegalStateException(msg))
        }
        val msg = "${engine.displayName} voice pack is not downloaded."
        lastErrorMessage = msg
        return Result.failure(IllegalStateException(msg))
    }

    /**
     * Backward-compatible Kokoro overload.
     */
    suspend fun synthesizeToPcmChunk(
        context: Context,
        text: String,
        voice: KokoroVoicePersona,
        prosody: ProsodySegmentEntity?,
        baseSpeed: Float,
        expressiveness: ExpressivenessLevel,
        isForeground: Boolean = true,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90
    ): Result<KokoroPcmChunk> = synthesizeToPcmChunk(
        context = context,
        text = text,
        engine = OfflineNeuralEngine.KOKORO,
        kokoroVoice = voice,
        pocketVoice = PocketVoicePersona.BRIA,
        kittenVoice = KittenVoicePersona.BELLA,
        prosody = prosody,
        baseSpeed = baseSpeed,
        expressiveness = expressiveness,
        isForeground = isForeground,
        leadPadMs = leadPadMs,
        tailPadMs = tailPadMs
    )

    /**
     * Synthesizes [text] using the selected offline neural [engine] directly to trimmed,
     * micro-faded mono PCM16 bytes ready for gapless AudioTrack streaming or M4A encoding.
     */
    suspend fun synthesizeToPcmChunk(
        context: Context,
        text: String,
        engine: OfflineNeuralEngine,
        kokoroVoice: KokoroVoicePersona,
        pocketVoice: PocketVoicePersona,
        kittenVoice: KittenVoicePersona,
        prosody: ProsodySegmentEntity?,
        baseSpeed: Float,
        expressiveness: ExpressivenessLevel,
        isForeground: Boolean = true,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90,
        pocketSpeedProfile: PocketSpeedProfile = PocketSpeedProfile.AUTO
    ): Result<KokoroPcmChunk> = withContext(Dispatchers.Default) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            val err = IllegalArgumentException("Cannot synthesize empty text.")
            lastErrorMessage = err.message
            return@withContext Result.failure(err)
        }

        val dir = ensureEngineReadyOrUpgrade(context, engine).getOrElse {
            return@withContext Result.failure(it)
        }
        val deviceProfile = deviceProfileFor(context)

        if (isForeground) foregroundWaiting.incrementAndGet()
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching {
            Process.setThreadPriority(
                if (isForeground) Process.THREAD_PRIORITY_MORE_FAVORABLE else Process.THREAD_PRIORITY_BACKGROUND
            )
        }
        try {
            mutex.withLock {
                try {
                    val tts = getOrInitLocked(engine, dir, isBritish = kokoroVoice.isBritish, deviceProfile = deviceProfile)
                    val effectiveSpeed = computeEffectiveSpeed(prosody, baseSpeed, expressiveness)
                    val pocketSteps = if (engine == OfflineNeuralEngine.POCKET) {
                        rtfController.resolveSteps(pocketSpeedProfile, deviceProfile, isForeground)
                            .also { lastActivePocketSteps = it }
                    } else {
                        0
                    }

                    val startNs = System.nanoTime()
                    val audio = when (engine) {
                        OfflineNeuralEngine.KOKORO -> tts.generate(
                            text = cleanText,
                            sid = kokoroVoice.speakerId,
                            speed = effectiveSpeed
                        )
                        OfflineNeuralEngine.KITTEN -> tts.generate(
                            text = cleanText,
                            sid = kittenVoice.speakerId,
                            speed = effectiveSpeed
                        )
                        OfflineNeuralEngine.POCKET -> {
                            val genConfig = buildPocketGenConfigLocked(
                                dir = dir,
                                pocketVoice = pocketVoice,
                                effectiveSpeed = effectiveSpeed,
                                numSteps = pocketSteps,
                                maxRefSeconds = deviceProfile.pocketMaxRefAudioSeconds
                            ).getOrElse {
                                lastErrorMessage = it.message
                                return@withLock Result.failure(it)
                            }
                            tts.generateWithConfig(
                                text = cleanText,
                                config = genConfig
                            )
                        }
                    }

                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val rawSamples = audio.samples
                    if (rawSamples.isEmpty()) {
                        val err = IllegalStateException("${engine.displayName} returned empty audio.")
                        lastErrorMessage = err.message
                        return@withLock Result.failure(err)
                    }
                    val sampleRate = audio.sampleRate.takeIf { it in 8000..48000 } ?: 24000
                    val audioMs = (rawSamples.size.toLong() * 1000L) / sampleRate
                    if (audioMs > 0L) {
                        val rtf = elapsedMs.toFloat() / audioMs.toFloat()
                        if (engine == OfflineNeuralEngine.POCKET && pocketSpeedProfile == PocketSpeedProfile.AUTO) {
                            rtfController.recordMeasurement(elapsedMs, audioMs, deviceProfile)
                        }
                        Log.d(
                            TAG,
                            "${engine.name} synth ${cleanText.length}ch -> ${audioMs}ms in ${elapsedMs}ms " +
                                "(RTF=${"%.2f".format(rtf)}, steps=$pocketSteps, tier=${deviceProfile.tier.name}, fg=$isForeground)"
                        )
                    }
                    val pcm16 = KokoroPcmProcessor.processAndEncodePcm16(
                        samples = rawSamples,
                        sampleRate = sampleRate,
                        leadPadMs = leadPadMs,
                        tailPadMs = tailPadMs
                    )
                    if (pcm16.isEmpty()) {
                        val err = IllegalStateException("${engine.displayName} returned silent audio.")
                        lastErrorMessage = err.message
                        return@withLock Result.failure(err)
                    }
                    lastErrorMessage = null
                    Result.success(KokoroPcmChunk(pcm16 = pcm16, sampleRate = sampleRate))
                } catch (e: Throwable) {
                    lastErrorMessage = e.localizedMessage?.take(160) ?: "${engine.displayName} synthesis failed."
                    Log.e(TAG, "${engine.displayName} offline synthesis failed", e)
                    Result.failure(e)
                }
            }
        } finally {
            if (prevPriority != null) runCatching { Process.setThreadPriority(prevPriority) }
            if (isForeground) foregroundWaiting.decrementAndGet()
        }
    }

    /**
     * Single-pass low-memory streaming synthesis: encodes each emitted float frame directly to
     * PCM16 once (no duplicate FloatArray buffering), forwards it immediately to [onPcm16Chunk],
     * and applies in-place micro-fades before returning the cacheable chunk.
     */
    suspend fun synthesizeStreamingToPcmChunk(
        context: Context,
        text: String,
        engine: OfflineNeuralEngine,
        kokoroVoice: KokoroVoicePersona,
        pocketVoice: PocketVoicePersona,
        kittenVoice: KittenVoicePersona,
        prosody: ProsodySegmentEntity?,
        baseSpeed: Float,
        expressiveness: ExpressivenessLevel,
        pocketSpeedProfile: PocketSpeedProfile = PocketSpeedProfile.AUTO,
        shouldContinue: () -> Boolean,
        onPcm16Chunk: (ByteArray, Int) -> Unit
    ): Result<KokoroPcmChunk> = withContext(Dispatchers.Default) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            val err = IllegalArgumentException("Cannot synthesize empty text.")
            lastErrorMessage = err.message
            return@withContext Result.failure(err)
        }

        val dir = ensureEngineReadyOrUpgrade(context, engine).getOrElse {
            return@withContext Result.failure(it)
        }
        val deviceProfile = deviceProfileFor(context)

        foregroundWaiting.incrementAndGet()
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
        try {
            mutex.withLock {
                try {
                    if (!shouldContinue()) {
                        return@withLock Result.failure(IllegalStateException("Synthesis cancelled."))
                    }
                    val tts = getOrInitLocked(engine, dir, isBritish = kokoroVoice.isBritish, deviceProfile = deviceProfile)
                    val effectiveSpeed = computeEffectiveSpeed(prosody, baseSpeed, expressiveness)
                    val fallbackSampleRate = runCatching { tts.sampleRate() }.getOrNull()
                        ?.takeIf { it in 8000..48000 } ?: 24000
                    val pocketSteps = if (engine == OfflineNeuralEngine.POCKET) {
                        rtfController.resolveSteps(pocketSpeedProfile, deviceProfile, isForeground = true)
                            .also { lastActivePocketSteps = it }
                    } else {
                        0
                    }

                    // Pre-size for ~1.5-2s of 24 kHz mono PCM16 to avoid repeated doubling copies on 4 GB RAM.
                    val pcmAccum = ByteArrayOutputStream((cleanText.length * 900).coerceIn(32 * 1024, 160 * 1024))
                    var totalSamplesEmitted = 0L
                    var aborted = false
                    var firstChunkMs = -1L
                    val startNs = System.nanoTime()

                    val callback: (FloatArray) -> Int = { chunkSamples ->
                        if (!shouldContinue()) {
                            aborted = true
                            0
                        } else {
                            if (chunkSamples.isNotEmpty()) {
                                if (firstChunkMs < 0L) {
                                    firstChunkMs = (System.nanoTime() - startNs) / 1_000_000L
                                }
                                val encoded = StreamingPcmJitterBuffer.encodeFloatToPcm16(chunkSamples)
                                pcmAccum.write(encoded)
                                totalSamplesEmitted += chunkSamples.size
                                onPcm16Chunk(encoded, fallbackSampleRate)
                            }
                            1
                        }
                    }

                    val audio = when (engine) {
                        OfflineNeuralEngine.POCKET -> {
                            val genConfig = buildPocketGenConfigLocked(
                                dir = dir,
                                pocketVoice = pocketVoice,
                                effectiveSpeed = effectiveSpeed,
                                numSteps = pocketSteps,
                                maxRefSeconds = deviceProfile.pocketMaxRefAudioSeconds
                            ).getOrElse {
                                lastErrorMessage = it.message
                                return@withLock Result.failure(it)
                            }
                            tts.generateWithConfigAndCallback(
                                text = cleanText,
                                config = genConfig,
                                callback = callback
                            )
                        }
                        OfflineNeuralEngine.KOKORO -> tts.generateWithCallback(
                            text = cleanText,
                            sid = kokoroVoice.speakerId,
                            speed = effectiveSpeed,
                            callback = callback
                        )
                        OfflineNeuralEngine.KITTEN -> tts.generateWithCallback(
                            text = cleanText,
                            sid = kittenVoice.speakerId,
                            speed = effectiveSpeed,
                            callback = callback
                        )
                    }

                    if (aborted || !shouldContinue()) {
                        return@withLock Result.failure(IllegalStateException("Synthesis cancelled."))
                    }

                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val sampleRate = audio.sampleRate.takeIf { it in 8000..48000 } ?: fallbackSampleRate
                    val finalPcm = if (pcmAccum.size() > 0) {
                        pcmAccum.toByteArray().also { bytes ->
                            StreamingPcmJitterBuffer.applyMicroFadesInPlace(bytes, sampleRate, fadeMs = 8)
                        }
                    } else if (audio.samples.isNotEmpty()) {
                        totalSamplesEmitted = audio.samples.size.toLong()
                        KokoroPcmProcessor.processAndEncodePcm16(
                            samples = audio.samples,
                            sampleRate = sampleRate,
                            leadPadMs = 25,
                            tailPadMs = 45
                        )
                    } else {
                        val err = IllegalStateException("${engine.displayName} returned empty audio.")
                        lastErrorMessage = err.message
                        return@withLock Result.failure(err)
                    }

                    if (finalPcm.isEmpty()) {
                        val err = IllegalStateException("${engine.displayName} returned silent audio.")
                        lastErrorMessage = err.message
                        return@withLock Result.failure(err)
                    }

                    val audioMs = ((totalSamplesEmitted.coerceAtLeast((finalPcm.size / 2).toLong())) * 1_000L) / sampleRate
                    if (audioMs > 0L) {
                        val rtf = elapsedMs.toFloat() / audioMs.toFloat()
                        if (engine == OfflineNeuralEngine.POCKET && pocketSpeedProfile == PocketSpeedProfile.AUTO) {
                            rtfController.recordMeasurement(elapsedMs, audioMs, deviceProfile)
                        }
                        Log.d(
                            TAG,
                            "${engine.name} stream ${cleanText.length}ch -> ${audioMs}ms in ${elapsedMs}ms " +
                                "(TTFA=${firstChunkMs}ms, RTF=${"%.2f".format(rtf)}, steps=$pocketSteps, tier=${deviceProfile.tier.name})"
                        )
                    }
                    lastErrorMessage = null
                    Result.success(KokoroPcmChunk(pcm16 = finalPcm, sampleRate = sampleRate))
                } catch (e: Throwable) {
                    lastErrorMessage = e.localizedMessage?.take(160) ?: "${engine.displayName} synthesis failed."
                    Log.e(TAG, "${engine.displayName} streaming synthesis failed", e)
                    Result.failure(e)
                }
            }
        } finally {
            if (prevPriority != null) runCatching { Process.setThreadPriority(prevPriority) }
            foregroundWaiting.decrementAndGet()
        }
    }

    suspend fun synthesizeToWavBytes(
        context: Context,
        text: String,
        voice: KokoroVoicePersona,
        prosody: ProsodySegmentEntity?,
        baseSpeed: Float,
        expressiveness: ExpressivenessLevel
    ): Result<ByteArray> = synthesizeToPcmChunk(
        context = context,
        text = text,
        voice = voice,
        prosody = prosody,
        baseSpeed = baseSpeed,
        expressiveness = expressiveness,
        isForeground = true
    ).map { chunk ->
        PcmWavEncoder.wrapPcm16MonoAsWav(chunk.pcm16, chunk.sampleRate)
    }

    private fun buildPocketGenConfigLocked(
        dir: File,
        pocketVoice: PocketVoicePersona,
        effectiveSpeed: Float,
        numSteps: Int,
        maxRefSeconds: Float
    ): Result<GenerationConfig> {
        val refWav = PocketModelSpec.resolveReferenceWav(dir, pocketVoice)
            ?: return Result.failure(IllegalStateException("Pocket TTS reference voice clip is missing."))
        val waveData = loadPocketRefWaveLocked(refWav, maxRefSeconds)
            ?: return Result.failure(IllegalStateException("Failed to read Pocket TTS reference clip."))
        return Result.success(
            GenerationConfig(
                silenceScale = 0.1f,
                speed = effectiveSpeed,
                sid = 0,
                referenceAudio = waveData.samples,
                referenceSampleRate = waveData.sampleRate,
                numSteps = numSteps.coerceIn(1, 5),
                extra = mapOf("max_reference_audio_len" to maxRefSeconds.toString())
            )
        )
    }

    private fun loadPocketRefWaveLocked(wavFile: File, maxRefSeconds: Float): WaveData? {
        val key = "${wavFile.canonicalPath}@${maxRefSeconds}"
        synchronized(pocketRefWaveCache) {
            pocketRefWaveCache[key]?.let { return it }
        }
        val loaded = runCatching { WaveReader.readWave(wavFile.canonicalPath) }
            .onFailure { Log.e(TAG, "WaveReader failed for ${wavFile.canonicalPath}", it) }
            .getOrNull()
        if (loaded != null && loaded.samples.isNotEmpty() && loaded.sampleRate > 0) {
            val trimmed = trimReferenceAudio(
                samples = loaded.samples,
                sampleRate = loaded.sampleRate,
                maxSeconds = maxRefSeconds
            )
            val cached = if (trimmed.size == loaded.samples.size) {
                loaded
            } else {
                WaveData(trimmed, loaded.sampleRate)
            }
            synchronized(pocketRefWaveCache) {
                pocketRefWaveCache[key] = cached
                while (pocketRefWaveCache.size > MAX_REF_WAVE_CACHE_ENTRIES) {
                    val eldestKey = pocketRefWaveCache.keys.firstOrNull() ?: break
                    pocketRefWaveCache.remove(eldestKey)
                }
            }
            return cached
        }
        return null
    }

    private fun resolveLexiconPath(modelDir: File, isBritish: Boolean): String {
        val preferred = if (isBritish) "lexicon-gb-en.txt" else "lexicon-us-en.txt"
        val fallback = if (isBritish) "lexicon-us-en.txt" else "lexicon-gb-en.txt"
        val chosen = listOf(preferred, fallback)
            .map { File(modelDir, it) }
            .firstOrNull { it.exists() && it.length() > 0L }
        return chosen?.absolutePath ?: ""
    }

    private fun resolveKittenLexiconPath(modelDir: File): String {
        val file = File(modelDir, KittenModelSpec.LEXICON_FILE_NAME)
        if (!file.isFile || file.length() < KittenModelSpec.LEXICON_MIN_BYTES) {
            throw IllegalStateException(
                "Kitten TTS is missing ${KittenModelSpec.LEXICON_FILE_NAME}. Open Settings to finish downloading it."
            )
        }
        return file.absolutePath
    }

    private fun getOrInitLocked(
        engine: OfflineNeuralEngine,
        modelDir: File,
        isBritish: Boolean,
        deviceProfile: DevicePerformanceProfile
    ): OfflineTts {
        val modelKeyPath = when (engine) {
            OfflineNeuralEngine.KOKORO -> File(modelDir, "model.int8.onnx").absolutePath
            OfflineNeuralEngine.KITTEN -> File(modelDir, "model.fp16.onnx").absolutePath
            OfflineNeuralEngine.POCKET -> File(modelDir, "lm_main.int8.onnx").absolutePath
        }
        val lexiconKey = if (engine == OfflineNeuralEngine.KOKORO) {
            if (isBritish) "gb" else "us"
        } else {
            "default"
        }
        val optimalThreads = computeOptimalThreadsFor(
            engine = engine,
            availableCores = Runtime.getRuntime().availableProcessors(),
            deviceProfile = deviceProfile
        )
        val voiceCacheCapacity = if (engine == OfflineNeuralEngine.POCKET) {
            deviceProfile.pocketVoiceCacheCapacity
        } else {
            0
        }

        val existing = offlineTts
        if (existing != null &&
            loadedEngine == engine &&
            loadedModelPath == modelKeyPath &&
            loadedLexiconKey == lexiconKey &&
            loadedThreads == optimalThreads &&
            loadedVoiceCacheCapacity == voiceCacheCapacity
        ) {
            return existing
        }

        runCatching { existing?.release() }
        if (loadedEngine != engine) {
            synchronized(pocketRefWaveCache) {
                pocketRefWaveCache.clear()
            }
        }

        val modelConfig = when (engine) {
            OfflineNeuralEngine.KOKORO -> OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = modelKeyPath,
                    voices = File(modelDir, "voices.bin").absolutePath,
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    dataDir = File(modelDir, "espeak-ng-data").absolutePath,
                    lexicon = resolveLexiconPath(modelDir, isBritish),
                    lang = "en",
                    lengthScale = 1.0f
                ),
                numThreads = optimalThreads,
                debug = false,
                provider = "cpu"
            )
            OfflineNeuralEngine.KITTEN -> OfflineTtsModelConfig(
                kitten = OfflineTtsKittenModelConfig(
                    model = modelKeyPath,
                    voices = File(modelDir, "voices.bin").absolutePath,
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    // sherpa-onnx >= 2.0.0 ignores espeak-ng dataDir and requires lexicon-en-us.txt
                    dataDir = "",
                    lengthScale = 1.0f,
                    lexicon = resolveKittenLexiconPath(modelDir)
                ),
                numThreads = optimalThreads,
                debug = false,
                provider = "cpu"
            )
            OfflineNeuralEngine.POCKET -> OfflineTtsModelConfig(
                pocket = OfflineTtsPocketModelConfig(
                    lmFlow = File(modelDir, "lm_flow.int8.onnx").absolutePath,
                    lmMain = modelKeyPath,
                    encoder = File(modelDir, "encoder.onnx").absolutePath,
                    decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
                    textConditioner = File(modelDir, "text_conditioner.onnx").absolutePath,
                    vocabJson = File(modelDir, "vocab.json").absolutePath,
                    tokenScoresJson = File(modelDir, "token_scores.json").absolutePath,
                    voiceEmbeddingCacheCapacity = voiceCacheCapacity
                ),
                numThreads = optimalThreads,
                debug = false,
                provider = "cpu"
            )
        }

        val ttsConfig = OfflineTtsConfig(
            model = modelConfig,
            maxNumSentences = if (engine == OfflineNeuralEngine.POCKET) 1 else 4,
            silenceScale = if (engine == OfflineNeuralEngine.POCKET) 0.1f else 0.2f
        )
        Log.i(
            TAG,
            "Initialized ${engine.displayName} OfflineTts (lexicon=$lexiconKey, threads=$optimalThreads, " +
                "voiceCache=$voiceCacheCapacity, tier=${deviceProfile.tier.name})"
        )
        val created = OfflineTts(assetManager = null, config = ttsConfig)
        offlineTts = created
        loadedEngine = engine
        loadedModelPath = modelKeyPath
        loadedLexiconKey = lexiconKey
        loadedThreads = optimalThreads
        loadedVoiceCacheCapacity = voiceCacheCapacity
        return created
    }

    fun releaseIfEngine(engine: OfflineNeuralEngine) {
        if (loadedEngine == engine) {
            release()
        }
    }

    fun release() {
        runCatching { offlineTts?.release() }
        offlineTts = null
        loadedEngine = null
        loadedModelPath = null
        loadedLexiconKey = null
        loadedThreads = 0
        loadedVoiceCacheCapacity = 0
        synchronized(pocketRefWaveCache) {
            pocketRefWaveCache.clear()
        }
    }
}
