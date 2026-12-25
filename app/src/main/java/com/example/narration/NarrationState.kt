package com.example.narration

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.example.data.ProsodySegmentEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SleepTimerOption(val label: String, val durationMs: Long?) {
    OFF("Off", null),
    MIN_15("15 min", 15 * 60 * 1000L),
    MIN_30("30 min", 30 * 60 * 1000L),
    MIN_45("45 min", 45 * 60 * 1000L),
    END_OF_CHAPTER("End of chapter", -1L)
}

enum class VoiceSource(val label: String) {
    STORED_TRACK("Stored Track"),
    AI_EXPRESSIVE("AI Voice"),
    KOKORO_NEURAL("Offline Neural"),
    OFFLINE_FALLBACK("Offline Fallback"),
    OFFLINE_DEVICE("Android TTS")
}

data class NarrationSnapshot(
    val bookId: Long? = null,
    val bookTitle: String = "",
    val chapterIndex: Int = 0,
    val chapterTitle: String = "",
    val paragraphIndex: Int = 0,
    val totalParagraphsInChapter: Int = 0,
    val totalChapters: Int = 0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isVisible: Boolean = false,
    val activeEmotion: String = "Reflective",
    val activeDeliveryNote: String = "",
    val activeProsody: ProsodySegmentEntity? = null,
    val voiceSource: VoiceSource = VoiceSource.AI_EXPRESSIVE,
    val isCurrentChapterStored: Boolean = false,
    val fallbackMessage: String? = null,
    val sleepTimerOption: SleepTimerOption = SleepTimerOption.OFF,
    val sleepTimerRemainingMs: Long? = null
)

object NarrationController {
    const val ACTION_PLAY = "com.example.narration.ACTION_PLAY"
    const val ACTION_PAUSE = "com.example.narration.ACTION_PAUSE"
    const val ACTION_TOGGLE = "com.example.narration.ACTION_TOGGLE"
    const val ACTION_NEXT = "com.example.narration.ACTION_NEXT"
    const val ACTION_PREV = "com.example.narration.ACTION_PREV"
    const val ACTION_NEXT_CHAPTER = "com.example.narration.ACTION_NEXT_CHAPTER"
    const val ACTION_PREV_CHAPTER = "com.example.narration.ACTION_PREV_CHAPTER"
    const val ACTION_STOP = "com.example.narration.ACTION_STOP"
    const val ACTION_SET_SLEEP_TIMER = "com.example.narration.ACTION_SET_SLEEP_TIMER"
    const val ACTION_RETRY_AI = "com.example.narration.ACTION_RETRY_AI"

    const val EXTRA_BOOK_ID = "extra_book_id"
    const val EXTRA_CHAPTER_INDEX = "extra_chapter_index"
    const val EXTRA_PARAGRAPH_INDEX = "extra_paragraph_index"
    const val EXTRA_SLEEP_OPTION = "extra_sleep_option"

    private val _state = MutableStateFlow(NarrationSnapshot())
    val state: StateFlow<NarrationSnapshot> = _state.asStateFlow()

    internal fun updateState(transform: (NarrationSnapshot) -> NarrationSnapshot) {
        _state.value = transform(_state.value)
    }

    internal fun resetState() {
        _state.value = NarrationSnapshot()
    }

    fun startPlayback(
        context: Context,
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int
    ) {
        val intent = Intent(context, NarrationService::class.java).apply {
            action = ACTION_PLAY
            putExtra(EXTRA_BOOK_ID, bookId)
            putExtra(EXTRA_CHAPTER_INDEX, chapterIndex)
            putExtra(EXTRA_PARAGRAPH_INDEX, paragraphIndex)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun sendAction(context: Context, action: String) {
        val intent = Intent(context, NarrationService::class.java).apply {
            this.action = action
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun pause(context: Context) {
        if (!_state.value.isVisible) return
        val intent = Intent(context, NarrationService::class.java).apply {
            action = ACTION_PAUSE
        }
        context.startService(intent)
    }

    fun stop(context: Context) {
        if (!_state.value.isVisible) return
        val intent = Intent(context, NarrationService::class.java).apply {
            action = ACTION_STOP
        }
        context.startService(intent)
    }

    fun setSleepTimer(context: Context, option: SleepTimerOption) {
        updateState { it.copy(sleepTimerOption = option) }
        if (!_state.value.isVisible) return
        val intent = Intent(context, NarrationService::class.java).apply {
            action = ACTION_SET_SLEEP_TIMER
            putExtra(EXTRA_SLEEP_OPTION, option.name)
        }
        context.startService(intent)
    }

    fun dismissFallbackNotice() {
        updateState { it.copy(fallbackMessage = null) }
    }
}
