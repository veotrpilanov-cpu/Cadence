package com.example.ai

import android.app.ActivityManager
import android.content.Context
import kotlin.math.abs

/**
 * User-selectable speed/quality profile for Kyutai Pocket TTS (flow-matching LSD steps).
 * AUTO adapts dynamically to device RAM/CPU tier and measured Real-Time Factor (RTF).
 */
enum class PocketSpeedProfile(
    val label: String,
    val badge: String,
    val summary: String,
    val fixedSteps: Int?
) {
    AUTO("Auto", "Smart", "Adapts steps to your device speed & temperature", null),
    ULTRA_FAST("Ultra Fast", "1 step", "Lightest CPU load via native 1-step decoding", 1),
    FAST("Fast", "2 steps", "Smooth & responsive on 4 GB / budget phones", 2),
    BALANCED("Balanced", "3 steps", "Rich voice with moderate CPU load", 3),
    RICH("Rich", "5 steps", "Maximum detail (best on faster devices)", 5)
}

enum class DevicePerformanceTier(val label: String) {
    LOW_SPEC("Memory-saver"),
    STANDARD("Standard")
}

/**
 * Device-aware runtime knobs tuned for <=4 GB RAM / big.LITTLE budget CPUs vs 6 GB+ phones.
 */
data class DevicePerformanceProfile(
    val tier: DevicePerformanceTier,
    val pocketThreads: Int,
    val pocketInitialNumSteps: Int,
    val pocketMaxRefAudioSeconds: Float,
    val pocketVoiceCacheCapacity: Int,
    val prefetchCacheMaxBytes: Long,
    val prefetchMinParagraphs: Int,
    val prefetchMaxParagraphs: Int,
    val prefetchMinChars: Int,
    val sentenceMaxChunkChars: Int,
    val jitterPrebufferMs: Int,
    val audioTrackBufferMultiplier: Int,
    val audioTrackMinBufferBytes: Int,
    val backgroundParagraphCooldownMs: Long,
    val allowEagerModelWarmup: Boolean,
    val allowLiveRollingChapterRender: Boolean
) {
    companion object {
        // Nominal "4 GB" Android devices typically report ~3.6-4.2 GiB totalMem after kernel/modem reserve.
        const val LOW_SPEC_RAM_THRESHOLD_BYTES = 4_600_000_000L

        const val LOW_SPEC_CACHE_BYTES = 8L * 1024L * 1024L      // ~2.8 min at 24 kHz mono PCM16
        const val STANDARD_CACHE_BYTES = 20L * 1024L * 1024L     // ~7.1 min at 24 kHz mono PCM16

        fun classify(
            totalRamBytes: Long,
            isLowRamDevice: Boolean,
            availableCores: Int
        ): DevicePerformanceProfile {
            val isLowSpec = isLowRamDevice ||
                (totalRamBytes in 1L..LOW_SPEC_RAM_THRESHOLD_BYTES) ||
                availableCores <= 4

            return if (isLowSpec) {
                // On budget 2+6 or 4+4 big.LITTLE SoCs (Helio G85, SD680, Exynos 850) or quad-core CPUs,
                // 2 threads stay on the fast cluster and avoid LITTLE-core barrier stalls and heat spikes.
                DevicePerformanceProfile(
                    tier = DevicePerformanceTier.LOW_SPEC,
                    pocketThreads = 2,
                    pocketInitialNumSteps = 2,
                    pocketMaxRefAudioSeconds = 6.0f,
                    pocketVoiceCacheCapacity = 2,
                    prefetchCacheMaxBytes = LOW_SPEC_CACHE_BYTES,
                    prefetchMinParagraphs = 2,
                    prefetchMaxParagraphs = 4,
                    prefetchMinChars = 900,
                    sentenceMaxChunkChars = 110,
                    jitterPrebufferMs = 320,
                    audioTrackBufferMultiplier = 8,
                    audioTrackMinBufferBytes = 64 * 1024,
                    backgroundParagraphCooldownMs = 60L,
                    allowEagerModelWarmup = false,
                    allowLiveRollingChapterRender = false
                )
            } else {
                DevicePerformanceProfile(
                    tier = DevicePerformanceTier.STANDARD,
                    pocketThreads = if (availableCores >= 6) 3 else 2,
                    pocketInitialNumSteps = 3,
                    pocketMaxRefAudioSeconds = 10.0f,
                    pocketVoiceCacheCapacity = 4,
                    prefetchCacheMaxBytes = STANDARD_CACHE_BYTES,
                    prefetchMinParagraphs = 5,
                    prefetchMaxParagraphs = 10,
                    prefetchMinChars = 2_000,
                    sentenceMaxChunkChars = 140,
                    jitterPrebufferMs = 180,
                    audioTrackBufferMultiplier = 6,
                    audioTrackMinBufferBytes = 48 * 1024,
                    backgroundParagraphCooldownMs = 0L,
                    allowEagerModelWarmup = true,
                    allowLiveRollingChapterRender = true
                )
            }
        }

        fun detect(context: Context): DevicePerformanceProfile {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            val totalRam = runCatching {
                am?.getMemoryInfo(memInfo)
                memInfo.totalMem
            }.getOrDefault(0L)
            val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            return classify(
                totalRamBytes = totalRam,
                isLowRamDevice = isLowRam,
                availableCores = cores
            )
        }
    }
}

/**
 * Hysteresis-protected RTF controller for Pocket TTS AUTO mode.
 * Automatically steps down LSD flow-matching steps when the CPU approaches real-time limits
 * (or thermally throttles), and cautiously steps back up once sustained headroom returns.
 */
class AdaptivePocketRtfController {
    companion object {
        const val MIN_STEPS = 1
        const val MAX_AUTO_STEPS = 3
        private const val EMA_ALPHA = 0.35f
        private const val STEP_DOWN_RTF = 0.92f
        private const val STEP_UP_RTF = 0.55f
        private const val SLOW_STREAK_TO_DROP = 2
        private const val FAST_STREAK_TO_RAISE = 4
        private const val MAX_VALID_RTF = 8.0f
    }

    private val lock = Any()
    private var autoSteps: Int? = null
    private var smoothedRtf: Float? = null
    private var slowStreak = 0
    private var fastStreak = 0

    fun currentSmoothedRtf(): Float? = synchronized(lock) { smoothedRtf }

    fun resolveSteps(
        profile: PocketSpeedProfile,
        device: DevicePerformanceProfile,
        isForeground: Boolean
    ): Int {
        profile.fixedSteps?.let { return it.coerceIn(1, 5) }
        synchronized(lock) {
            val baseline = device.pocketInitialNumSteps.coerceIn(MIN_STEPS, MAX_AUTO_STEPS)
            val current = autoSteps ?: baseline.also { autoSteps = it }
            return if (isForeground) current else current.coerceAtMost(baseline)
        }
    }

    fun recordMeasurement(
        elapsedMs: Long,
        audioMs: Long,
        device: DevicePerformanceProfile
    ): Int = synchronized(lock) {
        val baseline = device.pocketInitialNumSteps.coerceIn(MIN_STEPS, MAX_AUTO_STEPS)
        val current = autoSteps ?: baseline.also { autoSteps = it }
        if (elapsedMs <= 0L || audioMs < 250L) return current

        val rawRtf = (elapsedMs.toFloat() / audioMs.toFloat()).coerceIn(0.05f, MAX_VALID_RTF)
        val ema = smoothedRtf?.let { prev -> prev * (1f - EMA_ALPHA) + rawRtf * EMA_ALPHA } ?: rawRtf
        smoothedRtf = ema

        when {
            ema > STEP_DOWN_RTF -> {
                slowStreak++
                fastStreak = 0
                if (slowStreak >= SLOW_STREAK_TO_DROP && current > MIN_STEPS) {
                    autoSteps = current - 1
                    slowStreak = 0
                }
            }
            ema < STEP_UP_RTF -> {
                fastStreak++
                slowStreak = 0
                if (fastStreak >= FAST_STREAK_TO_RAISE && current < baseline) {
                    autoSteps = current + 1
                    fastStreak = 0
                }
            }
            else -> {
                slowStreak = 0
                fastStreak = 0
            }
        }
        autoSteps ?: baseline
    }

    fun reset() = synchronized(lock) {
        autoSteps = null
        smoothedRtf = null
        slowStreak = 0
        fastStreak = 0
    }
}

/**
 * Pure-Kotlin PCM16 streaming helper that:
 * 1) Trims excessive leading silence on the first chunk(s) only until speech begins,
 * 2) Accumulates a small jitter cushion (e.g. 320 ms on 4 GB / budget CPUs) before starting
 *    AudioTrack playback so frame-2 variance doesn't cause pops/underruns,
 * 3) Flushes everything cleanly at end-of-sentence so short 1-word utterances never stall.
 */
class StreamingPcmJitterBuffer(
    private val sampleRate: Int,
    private val prebufferMs: Int,
    private val silenceThresholdPcm16: Int = 131, // ~0.004f normalized
    private val leadPadMs: Int = 20
) {
    private val targetPrebufferBytes: Int =
        ((sampleRate.toLong() * prebufferMs.coerceAtLeast(0)) / 1_000L * 2L).toInt()
    private val leadPadBytes: Int =
        ((sampleRate.toLong() * leadPadMs.coerceAtLeast(0)) / 1_000L * 2L).toInt()

    private val pendingChunks = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var released = targetPrebufferBytes == 0
    private var speechStarted = false
    private val heldLeadSilence = ArrayDeque<ByteArray>()
    private var heldLeadBytes = 0

    fun offer(pcm16: ByteArray): List<ByteArray> {
        if (pcm16.isEmpty()) return emptyList()
        val aligned = if (pcm16.size and 1 == 0) pcm16 else pcm16.copyOf(pcm16.size - 1)
        if (aligned.isEmpty()) return emptyList()

        val readyToQueue = mutableListOf<ByteArray>()
        if (!speechStarted) {
            val firstVoicedByte = findFirstVoicedByteIndex(aligned, silenceThresholdPcm16)
            if (firstVoicedByte < 0) {
                // Retain the trailing leadPadBytes of silence for a natural onset without dropping quiet chunks.
                if (leadPadBytes > 0) {
                    val toRetain = if (aligned.size > leadPadBytes) {
                        val start = (aligned.size - leadPadBytes) and 1.inv()
                        aligned.copyOfRange(start, aligned.size)
                    } else {
                        aligned
                    }
                    heldLeadSilence.addLast(toRetain)
                    heldLeadBytes += toRetain.size
                    while (heldLeadBytes > leadPadBytes && heldLeadSilence.size > 1) {
                        val dropped = heldLeadSilence.removeFirst()
                        heldLeadBytes -= dropped.size
                    }
                }
                return emptyList()
            }
            speechStarted = true
            if (firstVoicedByte > 0) {
                val keepStart = (firstVoicedByte - leadPadBytes).coerceAtLeast(0) and 1.inv()
                readyToQueue.add(aligned.copyOfRange(keepStart, aligned.size))
                heldLeadSilence.clear()
                heldLeadBytes = 0
            } else {
                while (heldLeadSilence.isNotEmpty()) {
                    readyToQueue.add(heldLeadSilence.removeFirst())
                }
                heldLeadBytes = 0
                readyToQueue.add(aligned)
            }
        } else {
            readyToQueue.add(aligned)
        }

        if (released) return readyToQueue

        for (chunk in readyToQueue) {
            pendingChunks.addLast(chunk)
            pendingBytes += chunk.size
        }
        return if (pendingBytes >= targetPrebufferBytes) {
            released = true
            drainPending()
        } else {
            emptyList()
        }
    }

    fun drainFinal(): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        if (!speechStarted && heldLeadSilence.isNotEmpty()) {
            // Very quiet utterance fallback: emit retained samples instead of dropping completely.
            out.addAll(heldLeadSilence)
            heldLeadSilence.clear()
            heldLeadBytes = 0
        }
        released = true
        out.addAll(drainPending())
        return out
    }

    private fun drainPending(): List<ByteArray> {
        if (pendingChunks.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(pendingChunks.size)
        while (pendingChunks.isNotEmpty()) {
            out.add(pendingChunks.removeFirst())
        }
        pendingBytes = 0
        return out
    }

    companion object {
        fun findFirstVoicedByteIndex(pcm16: ByteArray, threshold: Int): Int {
            var i = 0
            val end = pcm16.size - 1
            while (i < end) {
                val lo = pcm16[i].toInt() and 0xFF
                val hi = pcm16[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toInt()
                if (abs(sample) >= threshold) return i
                i += 2
            }
            return -1
        }

        /**
         * Zero-allocation-overhead float (-1..1) -> little-endian PCM16 encoder (no ByteBuffer wrapper).
         */
        fun encodeFloatToPcm16(samples: FloatArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            var outIdx = 0
            for (s in samples) {
                val clamped = when {
                    s > 1.0f -> 1.0f
                    s < -1.0f -> -1.0f
                    else -> s
                }
                val pcmVal = (clamped * 32767.0f).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[outIdx++] = (pcmVal and 0xFF).toByte()
                out[outIdx++] = ((pcmVal shr 8) and 0xFF).toByte()
            }
            return out
        }

        /**
         * Applies an in-place linear fade-in/fade-out directly on little-endian mono PCM16 bytes
         * so cached paragraph chunks join seamlessly without allocating an extra copy.
         */
        fun applyMicroFadesInPlace(pcm16: ByteArray, sampleRate: Int, fadeMs: Int = 8) {
            val totalSamples = pcm16.size / 2
            if (totalSamples < 4 || sampleRate <= 0 || fadeMs <= 0) return
            val fadeSamples = (sampleRate.toLong() * fadeMs / 1_000L).toInt().coerceIn(1, totalSamples / 2)
            for (i in 0 until fadeSamples) {
                val gain = i.toFloat() / fadeSamples.toFloat()
                // Fade in
                val inPos = i * 2
                val inSample = ((pcm16[inPos + 1].toInt() shl 8) or (pcm16[inPos].toInt() and 0xFF)).toShort().toInt()
                val inFaded = (inSample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm16[inPos] = (inFaded and 0xFF).toByte()
                pcm16[inPos + 1] = ((inFaded shr 8) and 0xFF).toByte()

                // Fade out
                val outPos = (totalSamples - 1 - i) * 2
                val outSample = ((pcm16[outPos + 1].toInt() shl 8) or (pcm16[outPos].toInt() and 0xFF)).toShort().toInt()
                val outFaded = (outSample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm16[outPos] = (outFaded and 0xFF).toByte()
                pcm16[outPos + 1] = ((outFaded shr 8) and 0xFF).toByte()
            }
        }
    }
}
