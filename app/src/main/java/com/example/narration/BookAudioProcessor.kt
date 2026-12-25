package com.example.narration

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.example.ai.ChapterAudioChunker
import com.example.ai.ChapterAudioEncoder
import com.example.ai.ChapterTrackStitcher
import com.example.ai.GeminiAiSupport
import com.example.ai.GeminiProsodyEngine
import com.example.ai.HeuristicProsodyAnalyzer
import com.example.ai.NarrationTone
import com.example.ai.PocketSpeedProfile
import com.example.ai.TTS_CHUNK_FIRST_TIMEOUT_MS
import com.example.ai.TTS_CHUNK_RETRY_TIMEOUT_MS
import com.example.ai.TonePolicy
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

private const val TAG = "BookAudioProcessor"
private const val INTER_CHUNK_DELAY_MS = 1_100L
private const val INTER_CHAPTER_METADATA_DELAY_MS = 650L

enum class BookProcessOutcome {
    COMPLETED,
    RETRYABLE_FAILURE,
    FATAL_FAILURE
}

data class BookProcessingState(
    val bookId: Long,
    val isRunning: Boolean = false,
    val isMetadataOnly: Boolean = false,
    val engine: ProcessingEngine = ProcessingEngine.GEMINI_AI,
    val currentChapterIndex: Int = 0,
    val currentChapterTitle: String = "",
    val completedChapters: Int = 0,
    val totalChaptersToProcess: Int = 0,
    val completedParagraphs: Int = 0,
    val totalParagraphs: Int = 0,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val isComplete: Boolean = false
) {
    val progressFraction: Float
        get() = if (totalParagraphs <= 0) 0f
        else (completedParagraphs.toFloat() / totalParagraphs.toFloat()).coerceIn(0f, 1f)
}

/**
 * Coordinates durable whole-book processing via WorkManager:
 * - Option 4: Batch-analyzes chapter prosody & script metadata (~1–2 AI calls per chapter) and saves in Room.
 * - Option 1: Groups paragraphs into ~2,000-character TTS blocks (5–10x fewer calls), stitches with natural
 *   pauses and proportional per-paragraph timings, compresses to M4A/AAC, and stores locally for zero-fallback playback.
 */
object BookAudioProcessor {
    private val aiEngine = GeminiProsodyEngine.shared
    private var appContextRef: WeakReference<Context>? = null

    private val _states = MutableStateFlow<Map<Long, BookProcessingState>>(emptyMap())
    val states: StateFlow<Map<Long, BookProcessingState>> = _states.asStateFlow()

    fun isProcessing(bookId: Long): Boolean = _states.value[bookId]?.isRunning == true

    fun attachContext(context: Context) {
        appContextRef = WeakReference(context.applicationContext)
    }

    fun startBookProcessing(
        context: Context,
        libraryRepo: LibraryRepository,
        bookId: Long,
        voicePersona: GeminiVoicePersona,
        expressiveness: ExpressivenessLevel,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        metadataOnly: Boolean = false,
        replaceExisting: Boolean = false
    ) {
        val appContext = context.applicationContext
        appContextRef = WeakReference(appContext)
        val allowed = TonePolicy.normalizeEnabled(enabledTones)

        val input = Data.Builder()
            .putLong(BookProcessingWorker.KEY_BOOK_ID, bookId)
            .putString(BookProcessingWorker.KEY_ENGINE_NAME, ProcessingEngine.GEMINI_AI.name)
            .putString(BookProcessingWorker.KEY_VOICE_NAME, voicePersona.name)
            .putString(BookProcessingWorker.KEY_EXPRESSIVENESS_NAME, expressiveness.name)
            .putInt(BookProcessingWorker.KEY_ONLY_CHAPTER_INDEX, onlyChapterIndex ?: -1)
            .putBoolean(BookProcessingWorker.KEY_METADATA_ONLY, metadataOnly)
            .putStringArray(BookProcessingWorker.KEY_ENABLED_TONES, allowed.toTypedArray())
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<BookProcessingWorker>()
            .setInputData(input)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

        updateState(
            bookId,
            BookProcessingState(
                bookId = bookId,
                isRunning = true,
                isMetadataOnly = metadataOnly,
                engine = ProcessingEngine.GEMINI_AI,
                statusMessage = if (metadataOnly) {
                    "Queued chapter prosody analysis…"
                } else {
                    "Queued chunked chapter processing…"
                }
            )
        )

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            BookProcessingWorker.uniqueWorkName(bookId),
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * Enqueues offline Kokoro-82M rendering with no network requirement. Defaults to a rolling
     * window (current chapter + next 3 chapters) so audio stays ahead without multi-hour waits.
     */
    fun startKokoroBookProcessing(
        context: Context,
        bookId: Long,
        kokoroVoice: KokoroVoicePersona,
        expressiveness: ExpressivenessLevel,
        baseSpeed: Float = 1.0f,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        startChapterIndex: Int = 0,
        maxChaptersAhead: Int? = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
        offlineEngine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
        pocketVoice: PocketVoicePersona = PocketVoicePersona.BRIA,
        kittenVoice: KittenVoicePersona = KittenVoicePersona.BELLA,
        replaceExisting: Boolean = false
    ) {
        val appContext = context.applicationContext
        appContextRef = WeakReference(appContext)
        val allowed = TonePolicy.normalizeEnabled(enabledTones)
        val voiceLabel = KokoroBookProcessor.voiceDisplayNameFor(offlineEngine, kokoroVoice, pocketVoice, kittenVoice)

        val input = Data.Builder()
            .putLong(BookProcessingWorker.KEY_BOOK_ID, bookId)
            .putString(BookProcessingWorker.KEY_ENGINE_NAME, ProcessingEngine.KOKORO_OFFLINE.name)
            .putString(BookProcessingWorker.KEY_OFFLINE_ENGINE_NAME, offlineEngine.name)
            .putString(BookProcessingWorker.KEY_KOKORO_VOICE_NAME, kokoroVoice.name)
            .putString(BookProcessingWorker.KEY_POCKET_VOICE_NAME, pocketVoice.name)
            .putString(BookProcessingWorker.KEY_KITTEN_VOICE_NAME, kittenVoice.name)
            .putFloat(BookProcessingWorker.KEY_BASE_SPEED, baseSpeed.coerceIn(0.75f, 2.0f))
            .putString(BookProcessingWorker.KEY_EXPRESSIVENESS_NAME, expressiveness.name)
            .putInt(BookProcessingWorker.KEY_ONLY_CHAPTER_INDEX, onlyChapterIndex ?: -1)
            .putInt(BookProcessingWorker.KEY_START_CHAPTER_INDEX, startChapterIndex.coerceAtLeast(0))
            .putInt(BookProcessingWorker.KEY_MAX_CHAPTERS_AHEAD, maxChaptersAhead ?: -1)
            .putStringArray(BookProcessingWorker.KEY_ENABLED_TONES, allowed.toTypedArray())
            .build()

        val request = OneTimeWorkRequestBuilder<BookProcessingWorker>()
            .setInputData(input)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .build()

        updateState(
            bookId,
            BookProcessingState(
                bookId = bookId,
                isRunning = true,
                engine = ProcessingEngine.KOKORO_OFFLINE,
                currentChapterIndex = startChapterIndex.coerceAtLeast(0),
                statusMessage = if (onlyChapterIndex == null && maxChaptersAhead != null) {
                    "Queued next ${1 + maxChaptersAhead} sections ($voiceLabel)…"
                } else {
                    "Queued offline ${offlineEngine.displayName} audio ($voiceLabel)…"
                }
            )
        )

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            BookProcessingWorker.uniqueWorkName(bookId),
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    suspend fun processBookWithKokoroSuspending(
        context: Context,
        libraryRepo: LibraryRepository,
        bookId: Long,
        kokoroVoice: KokoroVoicePersona,
        expressiveness: ExpressivenessLevel,
        baseSpeed: Float = 1.0f,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        startChapterIndex: Int = 0,
        maxChaptersAhead: Int? = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
        offlineEngine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
        pocketVoice: PocketVoicePersona = PocketVoicePersona.BRIA,
        kittenVoice: KittenVoicePersona = KittenVoicePersona.BELLA,
        pocketSpeedProfile: PocketSpeedProfile = PocketSpeedProfile.AUTO,
        isStoppedCheck: () -> Boolean = { false },
        onProgress: (BookProcessingState) -> Unit = {}
    ): BookProcessOutcome = KokoroBookProcessor.processBookWithKokoro(
        context = context,
        libraryRepo = libraryRepo,
        bookId = bookId,
        kokoroVoice = kokoroVoice,
        expressiveness = expressiveness,
        baseSpeed = baseSpeed,
        onlyChapterIndex = onlyChapterIndex,
        enabledTones = enabledTones,
        startChapterIndex = startChapterIndex,
        maxChaptersAhead = maxChaptersAhead,
        offlineEngine = offlineEngine,
        pocketVoice = pocketVoice,
        kittenVoice = kittenVoice,
        pocketSpeedProfile = pocketSpeedProfile,
        isStoppedCheck = isStoppedCheck,
        emit = { state ->
            updateState(bookId, state)
            onProgress(state)
        }
    )

    fun cancelWorkQuietly(context: Context, bookId: Long) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(BookProcessingWorker.uniqueWorkName(bookId))
    }

    fun pauseProcessing(bookId: Long) {
        appContextRef?.get()?.let { ctx ->
            WorkManager.getInstance(ctx).cancelUniqueWork(BookProcessingWorker.uniqueWorkName(bookId))
        }
        val current = _states.value[bookId] ?: BookProcessingState(bookId)
        updateState(
            bookId,
            current.copy(
                isRunning = false,
                statusMessage = "Processing paused — progress saved"
            )
        )
    }

    fun dismissMessage(bookId: Long) {
        val current = _states.value[bookId] ?: return
        if (!current.isRunning) {
            _states.value = _states.value - bookId
        }
    }

    suspend fun processBookSuspending(
        libraryRepo: LibraryRepository,
        bookId: Long,
        voicePersona: GeminiVoicePersona,
        expressiveness: ExpressivenessLevel,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        metadataOnly: Boolean = false,
        isStoppedCheck: () -> Boolean = { false },
        onProgress: (BookProcessingState) -> Unit = {}
    ): BookProcessOutcome = withContext(Dispatchers.IO) {
        val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
        fun emit(state: BookProcessingState) {
            updateState(bookId, state)
            onProgress(state)
        }

        try {
            val allChapters = libraryRepo.getChapters(bookId)
            val targetChapters = if (onlyChapterIndex != null) {
                allChapters.filter { it.chapterIndex == onlyChapterIndex }
            } else {
                allChapters.filter { !it.isSkipped }
            }

            if (targetChapters.isEmpty()) {
                emit(
                    BookProcessingState(
                        bookId = bookId,
                        isRunning = false,
                        isMetadataOnly = metadataOnly,
                        errorMessage = "No narrative chapters selected to process (all are marked as skipped)."
                    )
                )
                return@withContext BookProcessOutcome.FATAL_FAILURE
            }

            val existingTracks = if (metadataOnly) {
                emptyMap()
            } else {
                libraryRepo.getChapterTracks(bookId).associateBy { it.chapterIndex }
            }

            val totalParagraphs = targetChapters.sumOf { it.paragraphs().size }
            var doneParagraphs = 0
            var doneChapters = 0

            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = true,
                    isMetadataOnly = metadataOnly,
                    totalChaptersToProcess = targetChapters.size,
                    totalParagraphs = totalParagraphs,
                    statusMessage = if (metadataOnly) {
                        "Directing prosody for ${targetChapters.size} chapters…"
                    } else {
                        "Preparing ${targetChapters.size} chapters in compact blocks…"
                    }
                )
            )

            for (chapter in targetChapters) {
                currentCoroutineContext().ensureActive()
                if (isStoppedCheck()) {
                    emit(
                        (_states.value[bookId] ?: BookProcessingState(bookId)).copy(
                            isRunning = false,
                            isMetadataOnly = metadataOnly,
                            statusMessage = "Processing paused — progress saved"
                        )
                    )
                    return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                }

                val paragraphs = chapter.paragraphs()
                val existingTrack = existingTracks[chapter.chapterIndex]
                if (!metadataOnly &&
                    existingTrack != null &&
                    existingTrack.voiceId == voicePersona.voiceId &&
                    File(existingTrack.audioFilePath).let { it.exists() && it.length() > 100L }
                ) {
                    doneParagraphs += paragraphs.size
                    doneChapters++
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            isMetadataOnly = false,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Already stored: ${chapter.title}"
                        )
                    )
                    continue
                }

                // STEP 1 (Option 4): Batch-analyze the entire chapter's prosody & script metadata
                val existingProsody = libraryRepo.getChapterProsody(bookId, chapter.chapterIndex)
                    .associateBy { it.paragraphIndex }
                val needsChapterAi = paragraphs.indices.any { idx ->
                    val seg = existingProsody[idx]
                    seg == null || seg.source != "AI"
                }

                var prosodyByIndex = existingProsody.mapValues { (_, seg) ->
                    TonePolicy.sanitizeProsody(seg, allowedTones)
                }

                if (needsChapterAi && paragraphs.isNotEmpty()) {
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            isMetadataOnly = metadataOnly,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Directing tone plan: ${chapter.title}…"
                        )
                    )
                    val chapterResult = aiEngine.analyzeChapterProsody(
                        bookId = bookId,
                        chapterIndex = chapter.chapterIndex,
                        chapterTitle = chapter.title,
                        paragraphs = paragraphs,
                        enabledTones = allowedTones,
                        existingByIndex = existingProsody,
                        onBatchComplete = { batchDone, batchTotal ->
                            emit(
                                BookProcessingState(
                                    bookId = bookId,
                                    isRunning = true,
                                    isMetadataOnly = metadataOnly,
                                    currentChapterIndex = chapter.chapterIndex,
                                    currentChapterTitle = chapter.title,
                                    completedChapters = doneChapters,
                                    totalChaptersToProcess = targetChapters.size,
                                    completedParagraphs = doneParagraphs,
                                    totalParagraphs = totalParagraphs,
                                    statusMessage = "Directing ${chapter.title} (batch $batchDone/$batchTotal)…"
                                )
                            )
                        }
                    )

                    if (chapterResult.isSuccess) {
                        val analyzed = chapterResult.getOrThrow()
                        libraryRepo.upsertProsodySegments(analyzed)
                        prosodyByIndex = analyzed.associateBy { it.paragraphIndex }
                        if (metadataOnly) delay(INTER_CHAPTER_METADATA_DELAY_MS)
                    } else {
                        val failure = GeminiAiSupport.classifyFailure(chapterResult.exceptionOrNull())
                        if (metadataOnly) {
                            Log.w(TAG, "Chapter prosody metadata failed for ch=${chapter.chapterIndex} [${failure.kind}]")
                            emit(
                                BookProcessingState(
                                    bookId = bookId,
                                    isRunning = false,
                                    isMetadataOnly = true,
                                    currentChapterIndex = chapter.chapterIndex,
                                    currentChapterTitle = chapter.title,
                                    completedChapters = doneChapters,
                                    totalChaptersToProcess = targetChapters.size,
                                    completedParagraphs = doneParagraphs,
                                    totalParagraphs = totalParagraphs,
                                    errorMessage = "Paused at ${chapter.title}: ${failure.userMessage}"
                                )
                            )
                            return@withContext if (failure.isTransient) {
                                BookProcessOutcome.RETRYABLE_FAILURE
                            } else {
                                BookProcessOutcome.FATAL_FAILURE
                            }
                        }
                        // For full audio generation, degrade gracefully to local heuristics for prosody.
                        val fallbackSegments = paragraphs.mapIndexed { idx, text ->
                            val existing = existingProsody[idx]
                            val seg = existing ?: HeuristicProsodyAnalyzer.analyze(
                                bookId = bookId,
                                chapterIndex = chapter.chapterIndex,
                                paragraphIndex = idx,
                                text = text,
                                enabledTones = allowedTones
                            )
                            TonePolicy.sanitizeProsody(seg, allowedTones)
                        }
                        libraryRepo.upsertProsodySegments(fallbackSegments)
                        prosodyByIndex = fallbackSegments.associateBy { it.paragraphIndex }
                    }
                }

                if (metadataOnly) {
                    doneParagraphs += paragraphs.size
                    doneChapters++
                    continue
                }

                // STEP 2 (Option 1): Group paragraphs into ~2,000-character synthesis blocks
                val chunks = ChapterAudioChunker.buildChunks(
                    bookId = bookId,
                    chapterIndex = chapter.chapterIndex,
                    paragraphs = paragraphs,
                    prosodiesByParagraph = prosodyByIndex,
                    enabledTones = allowedTones
                )
                val chunkParts = mutableListOf<ChapterTrackStitcher.ChunkWavPart>()

                for (chunk in chunks) {
                    currentCoroutineContext().ensureActive()
                    if (isStoppedCheck()) {
                        emit(
                            (_states.value[bookId] ?: BookProcessingState(bookId)).copy(
                                isRunning = false,
                                isMetadataOnly = false,
                                statusMessage = "Processing paused — progress saved"
                            )
                        )
                        return@withContext BookProcessOutcome.RETRYABLE_FAILURE
                    }

                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            isMetadataOnly = false,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "${chapter.title} · Block ${chunk.chunkIndex + 1}/${chunks.size}"
                        )
                    )

                    val chunkFile = libraryRepo.chunkCacheFileFor(
                        bookId = bookId,
                        chapterIndex = chapter.chapterIndex,
                        chunkIndex = chunk.chunkIndex,
                        voiceId = voicePersona.voiceId
                    )
                    if (!chunkFile.exists() || chunkFile.length() <= 100L) {
                        val audioRes = aiEngine.synthesizeSpeech(
                            prosody = chunk.dominantProsody,
                            rawText = chunk.combinedRawText,
                            voicePersona = voicePersona,
                            expressiveness = expressiveness,
                            enabledTones = allowedTones,
                            firstAttemptTimeoutMs = TTS_CHUNK_FIRST_TIMEOUT_MS,
                            retryTimeoutMs = TTS_CHUNK_RETRY_TIMEOUT_MS
                        )
                        if (audioRes.isFailure) {
                            val failure = GeminiAiSupport.classifyFailure(audioRes.exceptionOrNull())
                            Log.e(
                                TAG,
                                "Failed synthesizing ch=${chapter.chapterIndex} chunk=${chunk.chunkIndex} [${failure.kind}]: ${failure.userMessage}"
                            )
                            emit(
                                BookProcessingState(
                                    bookId = bookId,
                                    isRunning = false,
                                    isMetadataOnly = false,
                                    currentChapterIndex = chapter.chapterIndex,
                                    currentChapterTitle = chapter.title,
                                    completedChapters = doneChapters,
                                    totalChaptersToProcess = targetChapters.size,
                                    completedParagraphs = doneParagraphs,
                                    totalParagraphs = totalParagraphs,
                                    errorMessage = "Paused at ${chapter.title} (block ${chunk.chunkIndex + 1}/${chunks.size}): ${failure.userMessage}"
                                )
                            )
                            return@withContext if (failure.isTransient) {
                                BookProcessOutcome.RETRYABLE_FAILURE
                            } else {
                                BookProcessOutcome.FATAL_FAILURE
                            }
                        }
                        val audio = audioRes.getOrThrow()
                        FileOutputStream(chunkFile).use { it.write(audio.wavBytes) }
                        if (chunk.chunkIndex < chunks.lastIndex) {
                            delay(INTER_CHUNK_DELAY_MS)
                        }
                    }

                    chunkParts.add(
                        ChapterTrackStitcher.ChunkWavPart(
                            chunk = chunk,
                            file = chunkFile,
                            pauseAfterMs = chunk.pauseAfterChunkMs
                        )
                    )
                    doneParagraphs += chunk.paragraphIndices.size
                }

                // STEP 3: Stitch blocks with natural pauses + proportional paragraph timings, then compress to M4A
                val tempWavFile = libraryRepo.chapterTrackFileFor(bookId, chapter.chapterIndex, voicePersona.voiceId, "wav")
                val targetM4aFile = libraryRepo.chapterTrackFileFor(bookId, chapter.chapterIndex, voicePersona.voiceId, "m4a")
                val stitched = ChapterTrackStitcher.stitchChunks(chunkParts, tempWavFile)
                if (stitched != null) {
                    emit(
                        BookProcessingState(
                            bookId = bookId,
                            isRunning = true,
                            isMetadataOnly = false,
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            completedChapters = doneChapters,
                            totalChaptersToProcess = targetChapters.size,
                            completedParagraphs = doneParagraphs,
                            totalParagraphs = totalParagraphs,
                            statusMessage = "Compressing ${chapter.title} for offline storage…"
                        )
                    )
                    val encodedM4a = ChapterAudioEncoder.encodeWavToM4a(tempWavFile, targetM4aFile)
                    val finalTrackFile = if (encodedM4a != null) {
                        runCatching { tempWavFile.delete() }
                        encodedM4a
                    } else {
                        tempWavFile
                    }

                    libraryRepo.upsertChapterTrack(
                        ChapterAudioTrackEntity(
                            bookId = bookId,
                            chapterIndex = chapter.chapterIndex,
                            voiceId = voicePersona.voiceId,
                            audioFilePath = finalTrackFile.absolutePath,
                            durationMs = stitched.totalDurationMs,
                            sizeBytes = finalTrackFile.length(),
                            paragraphTimingsJson = stitched.timingsToJson()
                        )
                    )

                    // Remove temporary block WAVs and stale per-paragraph chunks once the M4A chapter track is stored.
                    chunkParts.forEach { part ->
                        runCatching { if (part.file.exists()) part.file.delete() }
                    }
                    paragraphs.indices.forEach { pIdx ->
                        val legacyChunk = libraryRepo.cacheFileFor(bookId, chapter.chapterIndex, pIdx, voicePersona.voiceId)
                        runCatching { if (legacyChunk.exists()) legacyChunk.delete() }
                        libraryRepo.updateCachedAudio(bookId, chapter.chapterIndex, pIdx, null, null)
                    }
                }
                doneChapters++
            }

            val doneMsg = if (metadataOnly) {
                "Saved tone & script directions for $doneChapters ${if (doneChapters == 1) "chapter" else "chapters"}"
            } else {
                "Stored $doneChapters ${if (doneChapters == 1) "chapter" else "chapters"} for offline listening"
            }
            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = false,
                    isMetadataOnly = metadataOnly,
                    completedChapters = doneChapters,
                    totalChaptersToProcess = targetChapters.size,
                    completedParagraphs = doneParagraphs,
                    totalParagraphs = totalParagraphs,
                    statusMessage = doneMsg,
                    isComplete = true
                )
            )
            BookProcessOutcome.COMPLETED
        } catch (e: CancellationException) {
            updateState(
                bookId,
                (_states.value[bookId] ?: BookProcessingState(bookId)).copy(
                    isRunning = false,
                    isMetadataOnly = metadataOnly,
                    statusMessage = "Processing paused — progress saved"
                )
            )
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Book processing failed for bookId=$bookId", e)
            val info = GeminiAiSupport.classifyFailure(e)
            emit(
                BookProcessingState(
                    bookId = bookId,
                    isRunning = false,
                    isMetadataOnly = metadataOnly,
                    errorMessage = info.userMessage
                )
            )
            if (info.isTransient) BookProcessOutcome.RETRYABLE_FAILURE else BookProcessOutcome.FATAL_FAILURE
        }
    }

    private fun updateState(bookId: Long, newState: BookProcessingState) {
        _states.value = _states.value + (bookId to newState)
    }
}
