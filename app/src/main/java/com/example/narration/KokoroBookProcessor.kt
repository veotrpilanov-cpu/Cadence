package com.example.narration

import android.content.Context
import android.util.Log
import com.example.ai.ChapterAudioEncoder
import com.example.ai.ChapterTrackStitcher
import com.example.ai.HeuristicProsodyAnalyzer
import com.example.ai.KittenModelManager
import com.example.ai.KokoroModelManager
import com.example.ai.KokoroPcmChunk
import com.example.ai.KokoroTtsEngine
import com.example.ai.OfflineModelRegistry
import com.example.ai.PcmWavEncoder
import com.example.ai.PocketSpeedProfile
import com.example.ai.TonePolicy
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ChapterEntity
import com.example.data.ExpressivenessLevel
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.LibraryRepository
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val KOKORO_PROC_TAG = "KokoroBookProcessor"

enum class ProcessingEngine {
    GEMINI_AI,
    KOKORO_OFFLINE;

    companion object {
        fun fromName(name: String?): ProcessingEngine =
            name?.let { runCatching { valueOf(it) }.getOrNull() } ?: GEMINI_AI
    }
}

/**
 * Selects the rolling chapter window to pre-render offline with Kokoro: the current chapter
 * plus the next [nextChaptersAhead] non-skipped chapters (default 3 -> up to 4 chapters total).
 */
object KokoroChapterWindowPlanner {
    const val DEFAULT_NEXT_CHAPTERS_AHEAD = 3

    fun selectTargetChapters(
        allChapters: List<ChapterEntity>,
        startChapterIndex: Int,
        onlyChapterIndex: Int? = null,
        maxChaptersAhead: Int? = DEFAULT_NEXT_CHAPTERS_AHEAD
    ): List<ChapterEntity> {
        if (onlyChapterIndex != null) {
            return allChapters.filter { it.chapterIndex == onlyChapterIndex }
        }
        val playable = allChapters
            .filter { !it.isSkipped }
            .sortedBy { it.chapterIndex }
        if (playable.isEmpty()) return emptyList()

        val fromAnchor = playable.filter { it.chapterIndex >= startChapterIndex }
            .ifEmpty { playable }
        return if (maxChaptersAhead == null || maxChaptersAhead < 0) {
            fromAnchor
        } else {
            fromAnchor.take(1 + maxChaptersAhead)
        }
    }
}

/**
 * Offline WorkManager processor that renders chapters using Kokoro-82M (INT8), persists
 * resumable per-paragraph WAVs under app-private filesDir, streams them directly into M4A
 * tracks with exact millisecond timings, and saves them to Room.
 */
object KokoroBookProcessor {

    fun voiceIdFor(persona: KokoroVoicePersona): String = "kokoro_${persona.name.lowercase()}"

    fun voiceIdFor(
        engine: OfflineNeuralEngine,
        kokoroVoice: KokoroVoicePersona,
        pocketVoice: PocketVoicePersona,
        kittenVoice: KittenVoicePersona
    ): String = when (engine) {
        OfflineNeuralEngine.KOKORO -> "kokoro_${kokoroVoice.name.lowercase()}"
        OfflineNeuralEngine.POCKET -> "pocket_${pocketVoice.name.lowercase()}"
        OfflineNeuralEngine.KITTEN -> "kitten_${kittenVoice.name.lowercase()}"
    }

    fun voiceDisplayNameFor(
        engine: OfflineNeuralEngine,
        kokoroVoice: KokoroVoicePersona,
        pocketVoice: PocketVoicePersona,
        kittenVoice: KittenVoicePersona
    ): String = when (engine) {
        OfflineNeuralEngine.KOKORO -> kokoroVoice.displayName
        OfflineNeuralEngine.POCKET -> pocketVoice.displayName
        OfflineNeuralEngine.KITTEN -> kittenVoice.displayName
    }

    fun chapterWorkDir(context: Context, bookId: Long, voiceId: String, chapterIndex: Int): File =
        File(context.applicationContext.filesDir, "kokoro_work/${bookId}_${voiceId}/ch_${chapterIndex}")

    fun paragraphWorkFile(
        context: Context,
        bookId: Long,
        voiceId: String,
        chapterIndex: Int,
        paragraphIndex: Int
    ): File = File(chapterWorkDir(context, bookId, voiceId, chapterIndex), "p_${paragraphIndex}.wav")

    private val activeBooks = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    fun isBookActivelyRendering(bookId: Long): Boolean = activeBooks.contains(bookId)

    /**
     * Atomically saves a rendered offline neural PCM16 paragraph to the shared kokoro_work folder so
     * live playback, prefetch, and background chapter building never synthesize the same passage twice.
     */
    fun saveParagraphChunk(
        context: Context,
        bookId: Long,
        kokoroVoice: KokoroVoicePersona,
        chapterIndex: Int,
        paragraphIndex: Int,
        chunk: KokoroPcmChunk
    ) = saveParagraphChunkForVoiceId(
        context = context,
        bookId = bookId,
        voiceId = voiceIdFor(kokoroVoice),
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex,
        chunk = chunk
    )

    fun saveParagraphChunkForVoiceId(
        context: Context,
        bookId: Long,
        voiceId: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        chunk: KokoroPcmChunk
    ) {
        if (chunk.pcm16.isEmpty() || chunk.sampleRate <= 0) return
        val dir = chapterWorkDir(context, bookId, voiceId, chapterIndex).apply { mkdirs() }
        val target = File(dir, "p_${paragraphIndex}.wav")
        if (target.exists() && target.length() > 100L) return
        val tmp = File(dir, "p_${paragraphIndex}.wav.tmp")
        runCatching {
            writePcm16WavDirect(tmp, chunk.pcm16, chunk.sampleRate)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            runCatching { tmp.delete() }
            Log.w(KOKORO_PROC_TAG, "Failed to persist p=$paragraphIndex ch=$chapterIndex: ${it.message}")
        }
    }

    /**
     * Writes mono 16-bit PCM directly to a WAV file without allocating a duplicate combined byte array.
     */
    private fun writePcm16WavDirect(targetFile: File, pcm16: ByteArray, sampleRate: Int) {
        val totalAudioLen = pcm16.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalAudioLen)
        }.array()

        BufferedOutputStream(FileOutputStream(targetFile), 32 * 1024).use { out ->
            out.write(header)
            out.write(pcm16)
        }
    }

    /**
     * Reuses a paragraph WAV already rendered by background import processing so live playback
     * never wastes CPU re-synthesizing the same passage.
     */
    fun loadCachedParagraphChunk(
        context: Context,
        bookId: Long,
        kokoroVoice: KokoroVoicePersona,
        chapterIndex: Int,
        paragraphIndex: Int
    ): KokoroPcmChunk? = loadCachedParagraphChunkForVoiceId(
        context = context,
        bookId = bookId,
        voiceId = voiceIdFor(kokoroVoice),
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex
    )

    fun loadCachedParagraphChunkForVoiceId(
        context: Context,
        bookId: Long,
        voiceId: String,
        chapterIndex: Int,
        paragraphIndex: Int
    ): KokoroPcmChunk? {
        val file = paragraphWorkFile(context, bookId, voiceId, chapterIndex, paragraphIndex)
        if (!file.exists() || file.length() <= 100L) return null
        val (pcm, sampleRate) = ChapterTrackStitcher.readPcm16FromWavFile(file) ?: return null
        return KokoroPcmChunk(pcm16 = pcm, sampleRate = sampleRate)
    }

    fun cleanupBookWorkDir(context: Context, bookId: Long) {
        val root = File(context.applicationContext.filesDir, "kokoro_work")
        val prefix = "${bookId}_"
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name.startsWith(prefix)) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    suspend fun processBookWithKokoro(
        context: Context,
        libraryRepo: LibraryRepository,
        bookId: Long,
        kokoroVoice: KokoroVoicePersona,
        expressiveness: ExpressivenessLevel,
        baseSpeed: Float,
        onlyChapterIndex: Int?,
        enabledTones: Set<String>,
        startChapterIndex: Int = 0,
        maxChaptersAhead: Int? = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
        offlineEngine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
        pocketVoice: PocketVoicePersona = PocketVoicePersona.BRIA,
        kittenVoice: KittenVoicePersona = KittenVoicePersona.BELLA,
        pocketSpeedProfile: PocketSpeedProfile = PocketSpeedProfile.AUTO,
        isStoppedCheck: () -> Boolean,
        emit: (BookProcessingState) -> Unit
    ): BookProcessOutcome = withContext(Dispatchers.IO) {
        val kokoroEngine = KokoroTtsEngine.shared
        val voiceId = voiceIdFor(offlineEngine, kokoroVoice, pocketVoice, kittenVoice)
        val voiceLabel = voiceDisplayNameFor(offlineEngine, kokoroVoice, pocketVoice, kittenVoice)
        val allowedTones = TonePolicy.normalizeEnabled(enabledTones)

        if (!OfflineModelRegistry.isEngineReady(context, offlineEngine)) {
            if (offlineEngine == OfflineNeuralEngine.KITTEN && KittenModelManager.hasBaseFilesReady(context)) {
                emit(
                    BookProcessingState(
                        bookId = bookId,
                        isRunning = true,
                        engine = ProcessingEngine.KOKORO_OFFLINE,
                        statusMessage = "Downloading Kitten TTS pronunciation dictionary…"
                    )
                )
                val upgradeRes = KittenModelManager.ensureLexiconReady(context)
                if (upgradeRes.isFailure) {
                    val reason = upgradeRes.exceptionOrNull()?.localizedMessage
                        ?: "Failed to fetch Kitten lexicon-en-us.txt."
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = false,
                            engine = ProcessingEngine.KOKORO_OFFLINE,
                            errorMessage = reason
                        )
                    )
                    return@withContext BookProcessOutcome.FATAL_FAILURE
                }
            } else {
                emit(
                    BookProcessingState(
                        bookId = bookId,
                        isRunning = false,
                        engine = ProcessingEngine.KOKORO_OFFLINE,
                        errorMessage = "${offlineEngine.displayName} voice pack is not downloaded — open Settings to download (${offlineEngine.sizeLabel})."
                    )
                )
                return@withContext BookProcessOutcome.FATAL_FAILURE
            }
        }

        if (!activeBooks.add(bookId)) {
            Log.d(KOKORO_PROC_TAG, "Book $bookId already has an active Kokoro renderer; skipping duplicate run.")
            return@withContext BookProcessOutcome.COMPLETED
        }

        try {
            val allChapters = libraryRepo.getChapters(bookId)
            val targetChapters = KokoroChapterWindowPlanner.selectTargetChapters(
                allChapters = allChapters,
                startChapterIndex = startChapterIndex,
                onlyChapterIndex = onlyChapterIndex,
                maxChaptersAhead = maxChaptersAhead
            )

            if (targetChapters.isEmpty()) {
                emit(
                    BookProcessingState(
                        bookId = bookId,
                        isRunning = false,
                        engine = ProcessingEngine.KOKORO_OFFLINE,
                        errorMessage = "No narrative chapters available to process (all are marked as skipped)."
                    )
                )
                return@withContext BookProcessOutcome.FATAL_FAILURE
            }

            val existingTracks = libraryRepo.getChapterTracks(bookId).associateBy { it.chapterIndex }
            val totalParagraphs = targetChapters.sumOf { it.paragraphs().size }
            var doneParagraphs = 0
            var doneChapters = 0
            val isRollingWindow = onlyChapterIndex == null && maxChaptersAhead != null

            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = true,
                    engine = ProcessingEngine.KOKORO_OFFLINE,
                    totalChaptersToProcess = targetChapters.size,
                    totalParagraphs = totalParagraphs,
                    statusMessage = if (isRollingWindow) {
                        "Preparing next ${targetChapters.size} ${if (targetChapters.size == 1) "section" else "sections"} with $voiceLabel…"
                    } else {
                        "Preparing ${targetChapters.size} offline sections with $voiceLabel…"
                    }
                )
            )

            for (chapter in targetChapters) {
                currentCoroutineContext().ensureActive()
                if (isStoppedCheck()) {
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = false,
                            engine = ProcessingEngine.KOKORO_OFFLINE,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Offline processing paused ($doneParagraphs/$totalParagraphs) — progress saved"
                        )
                    )
                    return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                }

                val paragraphs = chapter.paragraphs()
                val existingTrack = existingTracks[chapter.chapterIndex]
                if (existingTrack != null &&
                    existingTrack.voiceId == voiceId &&
                    File(existingTrack.audioFilePath).let { it.exists() && it.length() > 100L }
                ) {
                    doneParagraphs += paragraphs.size
                    doneChapters++
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            engine = ProcessingEngine.KOKORO_OFFLINE,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Already ready: ${chapter.title}"
                        )
                    )
                    continue
                }

                if (paragraphs.isEmpty()) {
                    doneChapters++
                    continue
                }

                // Resolve local prosody metadata without any network calls
                val existingProsody = libraryRepo.getChapterProsody(bookId, chapter.chapterIndex)
                    .associateBy { it.paragraphIndex }
                val prosodies = paragraphs.mapIndexed { idx, text ->
                    val seg = existingProsody[idx] ?: HeuristicProsodyAnalyzer.analyze(
                        bookId = bookId,
                        chapterIndex = chapter.chapterIndex,
                        paragraphIndex = idx,
                        text = text,
                        enabledTones = allowedTones
                    )
                    TonePolicy.sanitizeProsody(seg, allowedTones)
                }
                val newHeuristics = prosodies.filterIndexed { idx, _ -> !existingProsody.containsKey(idx) }
                if (newHeuristics.isNotEmpty()) {
                    libraryRepo.upsertProsodySegments(newHeuristics)
                }

                // Persistent per-paragraph folder survives pauses, OS stops, and retries.
                val chapterWorkDir = chapterWorkDir(context, bookId, voiceId, chapter.chapterIndex).apply {
                    mkdirs()
                }
                val wavParts = mutableListOf<ChapterTrackStitcher.WavPart>()
                var chapterCommitted = false

                for ((pIdx, text) in paragraphs.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (isStoppedCheck()) {
                        emit(
                            BookProcessingState(
                                bookId = bookId,
                                isRunning = false,
                                engine = ProcessingEngine.KOKORO_OFFLINE,
                                currentChapterIndex = chapter.chapterIndex,
                                currentChapterTitle = chapter.title,
                                completedChapters = doneChapters,
                                totalChaptersToProcess = targetChapters.size,
                                completedParagraphs = doneParagraphs,
                                totalParagraphs = totalParagraphs,
                                statusMessage = "Offline processing paused ($doneParagraphs/$totalParagraphs) — progress saved"
                            )
                        )
                        return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                    }

                    val cleanText = text.trim()
                    if (cleanText.isNotEmpty()) {
                        val partFile = File(chapterWorkDir, "p_${pIdx}.wav")
                        val prosody = prosodies[pIdx]

                        if (!partFile.exists() || partFile.length() <= 100L) {
                            // Yield completely whenever live narration or its rolling prefetch needs CPU.
                            while (kokoroEngine.isLiveNarrationBusy && !isStoppedCheck()) {
                                delay(160L)
                                currentCoroutineContext().ensureActive()
                            }
                            if (isStoppedCheck()) {
                                emit(
                                    BookProcessingState(
                                        bookId = bookId,
                                        isRunning = false,
                                        engine = ProcessingEngine.KOKORO_OFFLINE,
                                        currentChapterIndex = chapter.chapterIndex,
                                        currentChapterTitle = chapter.title,
                                        completedChapters = doneChapters,
                                        totalChaptersToProcess = targetChapters.size,
                                        completedParagraphs = doneParagraphs,
                                        totalParagraphs = totalParagraphs,
                                        statusMessage = "Offline processing paused ($doneParagraphs/$totalParagraphs) — progress saved"
                                    )
                                )
                                return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                            }

                            // Re-check disk after yielding: live playback or prefetch may have just saved this paragraph.
                            if (!partFile.exists() || partFile.length() <= 100L) {
                                emit(
                                    BookProcessingState(
                                        bookId = bookId,
                                        isRunning = true,
                                        engine = ProcessingEngine.KOKORO_OFFLINE,
                                        currentChapterIndex = chapter.chapterIndex,
                                        currentChapterTitle = chapter.title,
                                        completedChapters = doneChapters,
                                        totalChaptersToProcess = targetChapters.size,
                                        completedParagraphs = doneParagraphs,
                                        totalParagraphs = totalParagraphs,
                                        statusMessage = "$voiceLabel · ${chapter.title} (${pIdx + 1}/${paragraphs.size})"
                                    )
                                )

                                val chunkRes = kokoroEngine.synthesizeToPcmChunk(
                                    context = context,
                                    text = cleanText,
                                    engine = offlineEngine,
                                    kokoroVoice = kokoroVoice,
                                    pocketVoice = pocketVoice,
                                    kittenVoice = kittenVoice,
                                    prosody = prosody,
                                    baseSpeed = baseSpeed,
                                    expressiveness = expressiveness,
                                    isForeground = false,
                                    leadPadMs = 30,
                                    tailPadMs = 70,
                                    pocketSpeedProfile = pocketSpeedProfile
                                )
                                if (chunkRes.isFailure) {
                                    val errMsg = chunkRes.exceptionOrNull()?.localizedMessage ?: "${offlineEngine.displayName} synthesis failed."
                                    Log.e(KOKORO_PROC_TAG, "Failed ch=${chapter.chapterIndex} p=$pIdx: $errMsg")
                                    emit(
                                        BookProcessingState(
                                            bookId = bookId,
                                            isRunning = false,
                                            engine = ProcessingEngine.KOKORO_OFFLINE,
                                            currentChapterIndex = chapter.chapterIndex,
                                            currentChapterTitle = chapter.title,
                                            completedChapters = doneChapters,
                                            totalChaptersToProcess = targetChapters.size,
                                            completedParagraphs = doneParagraphs,
                                            totalParagraphs = totalParagraphs,
                                            errorMessage = "Paused at ${chapter.title} (${pIdx + 1}/${paragraphs.size}): $errMsg"
                                        )
                                    )
                                    return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                                }
                                val chunk = chunkRes.getOrThrow()
                                val tmpPart = File(chapterWorkDir, "p_${pIdx}.wav.tmp")
                                writePcm16WavDirect(tmpPart, chunk.pcm16, chunk.sampleRate)
                                if (!tmpPart.renameTo(partFile)) {
                                    tmpPart.copyTo(partFile, overwrite = true)
                                    tmpPart.delete()
                                }
                                val cooldownMs = kokoroEngine.deviceProfileFor(context).backgroundParagraphCooldownMs
                                if (cooldownMs > 0L) {
                                    delay(cooldownMs)
                                }
                            }
                        }

                        val pauseAfter = prosody.pauseAfterMs.coerceIn(220, 900)
                        wavParts.add(
                            ChapterTrackStitcher.WavPart(
                                paragraphIndex = pIdx,
                                file = partFile,
                                pauseAfterMs = pauseAfter
                            )
                        )
                    }
                    doneParagraphs++
                }

                if (wavParts.isNotEmpty()) {
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            engine = ProcessingEngine.KOKORO_OFFLINE,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Saving ${chapter.title} for instant playback…"
                        )
                    )

                    val targetM4aFile = libraryRepo.chapterTrackFileFor(bookId, chapter.chapterIndex, voiceId, "m4a")
                    val directTrack = ChapterAudioEncoder.encodeWavPartsToM4a(wavParts, targetM4aFile)
                    val committedTrack = if (directTrack != null) {
                        directTrack
                    } else {
                        val fallbackWavFile = libraryRepo.chapterTrackFileFor(bookId, chapter.chapterIndex, voiceId, "wav")
                        ChapterTrackStitcher.stitch(wavParts, fallbackWavFile)
                    }

                    if (committedTrack != null) {
                        libraryRepo.upsertChapterTrack(
                            ChapterAudioTrackEntity(
                                bookId = bookId,
                                chapterIndex = chapter.chapterIndex,
                                voiceId = voiceId,
                                audioFilePath = committedTrack.outputFile.absolutePath,
                                durationMs = committedTrack.totalDurationMs,
                                sizeBytes = committedTrack.sizeBytes,
                                paragraphTimingsJson = committedTrack.timingsToJson()
                            )
                        )
                        chapterCommitted = true
                    }
                }
                if (chapterCommitted) {
                    runCatching { chapterWorkDir.deleteRecursively() }
                }
                doneChapters++
            }

            val doneLabel = if (isRollingWindow) {
                "Next $doneChapters ${if (doneChapters == 1) "section" else "sections"} ready offline"
            } else {
                "Offline ${offlineEngine.displayName} audio ready ($doneChapters ${if (doneChapters == 1) "section" else "sections"})"
            }
            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = false,
                    engine = ProcessingEngine.KOKORO_OFFLINE,
                    completedChapters = doneChapters,
                    totalChaptersToProcess = targetChapters.size,
                    completedParagraphs = doneParagraphs,
                    totalParagraphs = totalParagraphs,
                    statusMessage = doneLabel,
                    isComplete = true
                )
            )
            BookProcessOutcome.COMPLETED
        } catch (e: CancellationException) {
            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = false,
                    engine = ProcessingEngine.KOKORO_OFFLINE,
                    statusMessage = "Offline processing paused — completed paragraphs saved"
                )
            )
            throw e
        } catch (t: Throwable) {
            Log.e(KOKORO_PROC_TAG, "Kokoro offline book processing failed", t)
            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = false,
                    engine = ProcessingEngine.KOKORO_OFFLINE,
                    errorMessage = t.localizedMessage?.take(140) ?: "Offline audio generation paused — tap Resume to continue."
                )
            )
            BookProcessOutcome.RETRYABLE_FAILURE
        } finally {
            activeBooks.remove(bookId)
        }
    }
}
