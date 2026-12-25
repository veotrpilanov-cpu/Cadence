package com.example.narration

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.CadenceApplication
import com.example.ai.NarrationTone
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Durable WorkManager worker that processes book chapters once into compressed offline
 * audiobook tracks (via either Gemini AI or on-device Kokoro), surviving app swipes and restarts.
 */
class BookProcessingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val bookId = inputData.getLong(KEY_BOOK_ID, -1L)
        if (bookId <= 0L) return Result.failure()

        val engine = ProcessingEngine.fromName(inputData.getString(KEY_ENGINE_NAME))
        val offlineEngine = inputData.getString(KEY_OFFLINE_ENGINE_NAME)?.let {
            runCatching { OfflineNeuralEngine.valueOf(it) }.getOrNull()
        } ?: OfflineNeuralEngine.KOKORO
        val voiceName = inputData.getString(KEY_VOICE_NAME)
        val kokoroVoiceName = inputData.getString(KEY_KOKORO_VOICE_NAME)
        val pocketVoiceName = inputData.getString(KEY_POCKET_VOICE_NAME)
        val kittenVoiceName = inputData.getString(KEY_KITTEN_VOICE_NAME)
        val baseSpeed = inputData.getFloat(KEY_BASE_SPEED, 1.0f).coerceIn(0.75f, 2.0f)
        val expressivenessName = inputData.getString(KEY_EXPRESSIVENESS_NAME)
        val onlyChapter = inputData.getInt(KEY_ONLY_CHAPTER_INDEX, -1).takeIf { it >= 0 }
        val startChapterIndex = inputData.getInt(KEY_START_CHAPTER_INDEX, 0).coerceAtLeast(0)
        val maxChaptersAheadRaw = inputData.getInt(
            KEY_MAX_CHAPTERS_AHEAD,
            KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD
        )
        val maxChaptersAhead = maxChaptersAheadRaw.takeIf { it >= 0 }
        val metadataOnly = inputData.getBoolean(KEY_METADATA_ONLY, false)
        val enabledTones = inputData.getStringArray(KEY_ENABLED_TONES)?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: NarrationTone.defaultEnabledLabels

        val voicePersona = voiceName?.let { runCatching { GeminiVoicePersona.valueOf(it) }.getOrNull() }
            ?: GeminiVoicePersona.KORE
        val kokoroVoice = kokoroVoiceName?.let { runCatching { KokoroVoicePersona.valueOf(it) }.getOrNull() }
            ?: KokoroVoicePersona.HEART
        val pocketVoice = pocketVoiceName?.let { runCatching { PocketVoicePersona.valueOf(it) }.getOrNull() }
            ?: PocketVoicePersona.BRIA
        val kittenVoice = kittenVoiceName?.let { runCatching { KittenVoicePersona.valueOf(it) }.getOrNull() }
            ?: KittenVoicePersona.BELLA
        val expressiveness = expressivenessName?.let { runCatching { ExpressivenessLevel.valueOf(it) }.getOrNull() }
            ?: ExpressivenessLevel.BALANCED

        val app = applicationContext as CadenceApplication
        var lastProgressEmitMs = 0L
        val emitProgress: (BookProcessingState) -> Unit = { state ->
            val now = System.currentTimeMillis()
            val forceEmit = !state.isRunning || state.isComplete || state.errorMessage != null
            if (forceEmit || now - lastProgressEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                lastProgressEmitMs = now
                setProgressAsync(
                    Data.Builder()
                        .putInt(KEY_COMPLETED_PARAGRAPHS, state.completedParagraphs)
                        .putInt(KEY_TOTAL_PARAGRAPHS, state.totalParagraphs)
                        .putString(KEY_STATUS_MESSAGE, state.statusMessage)
                        .build()
                )
            }
        }

        return try {
            val outcome = when (engine) {
                ProcessingEngine.KOKORO_OFFLINE -> {
                    BookAudioProcessor.processBookWithKokoroSuspending(
                        context = applicationContext,
                        libraryRepo = app.libraryRepository,
                        bookId = bookId,
                        kokoroVoice = kokoroVoice,
                        expressiveness = expressiveness,
                        baseSpeed = baseSpeed,
                        onlyChapterIndex = onlyChapter,
                        enabledTones = enabledTones,
                        startChapterIndex = startChapterIndex,
                        maxChaptersAhead = maxChaptersAhead,
                        offlineEngine = offlineEngine,
                        pocketVoice = pocketVoice,
                        kittenVoice = kittenVoice,
                        pocketSpeedProfile = app.preferencesRepository.preferences.first().pocketSpeedProfile,
                        isStoppedCheck = { isStopped },
                        onProgress = emitProgress
                    )
                }
                ProcessingEngine.GEMINI_AI -> {
                    BookAudioProcessor.processBookSuspending(
                        libraryRepo = app.libraryRepository,
                        bookId = bookId,
                        voicePersona = voicePersona,
                        expressiveness = expressiveness,
                        onlyChapterIndex = onlyChapter,
                        enabledTones = enabledTones,
                        metadataOnly = metadataOnly,
                        isStoppedCheck = { isStopped },
                        onProgress = emitProgress
                    )
                }
            }
            when (outcome) {
                BookProcessOutcome.COMPLETED -> Result.success()
                BookProcessOutcome.RETRYABLE_FAILURE -> {
                    val maxAttempts = if (engine == ProcessingEngine.KOKORO_OFFLINE) 12 else 3
                    if (runAttemptCount < maxAttempts) Result.retry() else Result.failure()
                }
                BookProcessOutcome.FATAL_FAILURE -> Result.failure()
            }
        } catch (e: CancellationException) {
            throw e
        }
    }

    companion object {
        private const val PROGRESS_EMIT_INTERVAL_MS = 2_000L

        const val KEY_BOOK_ID = "book_id"
        const val KEY_ENGINE_NAME = "engine_name"
        const val KEY_OFFLINE_ENGINE_NAME = "offline_engine_name"
        const val KEY_VOICE_NAME = "voice_name"
        const val KEY_KOKORO_VOICE_NAME = "kokoro_voice_name"
        const val KEY_POCKET_VOICE_NAME = "pocket_voice_name"
        const val KEY_KITTEN_VOICE_NAME = "kitten_voice_name"
        const val KEY_BASE_SPEED = "base_speed"
        const val KEY_EXPRESSIVENESS_NAME = "expressiveness_name"
        const val KEY_ONLY_CHAPTER_INDEX = "only_chapter_index"
        const val KEY_START_CHAPTER_INDEX = "start_chapter_index"
        const val KEY_MAX_CHAPTERS_AHEAD = "max_chapters_ahead"
        const val KEY_METADATA_ONLY = "metadata_only"
        const val KEY_ENABLED_TONES = "enabled_tones"
        const val KEY_COMPLETED_PARAGRAPHS = "completed_paragraphs"
        const val KEY_TOTAL_PARAGRAPHS = "total_paragraphs"
        const val KEY_STATUS_MESSAGE = "status_message"

        fun uniqueWorkName(bookId: Long): String = "cadence_process_book_$bookId"
    }
}
