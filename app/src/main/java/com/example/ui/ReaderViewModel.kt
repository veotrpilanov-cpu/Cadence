package com.example.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiAiSupport
import com.example.ai.GeminiProsodyEngine
import com.example.ai.HeuristicProsodyAnalyzer
import com.example.ai.NarrationTone
import com.example.data.BookEntity
import com.example.data.BookmarkEntity
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ChapterEntity
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.LibraryRepository
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.ProsodySegmentEntity
import com.example.narration.BookAudioProcessor
import com.example.narration.BookProcessingState
import com.example.parsers.SectionClassifier
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModel(
    private val bookId: Long,
    private val libraryRepo: LibraryRepository
) : ViewModel() {

    private val aiEngine = GeminiProsodyEngine.shared

    val book: StateFlow<BookEntity?> = libraryRepo.observeBook(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val chapters: StateFlow<List<ChapterEntity>> = libraryRepo.observeChapters(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chapterTracks: StateFlow<Map<Int, ChapterAudioTrackEntity>> =
        libraryRepo.observeBookTracks(bookId)
            .map { list -> list.associateBy { it.chapterIndex } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val processingState: StateFlow<BookProcessingState?> =
        BookAudioProcessor.states
            .map { it[bookId] }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val bookmarks: StateFlow<List<BookmarkEntity>> = libraryRepo.observeBookmarksForBook(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _currentChapterIndex = MutableStateFlow(0)
    val currentChapterIndex: StateFlow<Int> = _currentChapterIndex.asStateFlow()

    private val _initializedFromBook = MutableStateFlow(false)

    val chapterProsody: StateFlow<Map<Int, ProsodySegmentEntity>> =
        _currentChapterIndex.flatMapLatest { chapterIdx ->
            libraryRepo.observeChapterProsody(bookId, chapterIdx)
                .map { list -> list.associateBy { it.paragraphIndex } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _analyzingParagraph = MutableStateFlow<Int?>(null)
    val analyzingParagraph: StateFlow<Int?> = _analyzingParagraph.asStateFlow()

    private val _inspectedError = MutableStateFlow<String?>(null)
    val inspectedError: StateFlow<String?> = _inspectedError.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = libraryRepo.getBook(bookId)
            if (loaded != null && !_initializedFromBook.value) {
                _currentChapterIndex.value = loaded.currentChapterIndex
                _initializedFromBook.value = true
            }
        }
    }

    fun selectChapter(chapterIndex: Int) {
        val count = chapters.value.size
        if (count == 0) return
        val clamped = chapterIndex.coerceIn(0, count - 1)
        _currentChapterIndex.value = clamped
        viewModelScope.launch {
            libraryRepo.updateProgress(bookId, clamped, 0)
        }
    }

    fun syncChapterFromNarration(chapterIndex: Int) {
        if (chapterIndex != _currentChapterIndex.value) {
            _currentChapterIndex.value = chapterIndex
        }
    }

    fun toggleChapterSkipped(chapter: ChapterEntity) {
        viewModelScope.launch {
            libraryRepo.setChapterSkipped(chapter.id, !chapter.isSkipped)
        }
    }

    fun autoSkipFrontMatter() {
        viewModelScope.launch {
            val all = chapters.value
            for (ch in all) {
                val classified = SectionClassifier.classify(
                    title = ch.title,
                    paragraphs = ch.paragraphs(),
                    chapterIndex = ch.chapterIndex,
                    totalChapters = all.size
                )
                if (classified.shouldSkipByDefault && !ch.isSkipped) {
                    libraryRepo.setChapterSkipped(ch.id, true)
                }
            }
        }
    }

    fun processBookAudio(
        context: Context,
        voicePersona: GeminiVoicePersona,
        expressiveness: ExpressivenessLevel,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        metadataOnly: Boolean = false
    ) {
        BookAudioProcessor.startBookProcessing(
            context = context,
            libraryRepo = libraryRepo,
            bookId = bookId,
            voicePersona = voicePersona,
            expressiveness = expressiveness,
            onlyChapterIndex = onlyChapterIndex,
            enabledTones = enabledTones,
            metadataOnly = metadataOnly
        )
    }

    fun processBookWithKokoro(
        context: Context,
        kokoroVoice: KokoroVoicePersona,
        expressiveness: ExpressivenessLevel,
        baseSpeed: Float = 1.0f,
        onlyChapterIndex: Int? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        maxChaptersAhead: Int? = com.example.narration.KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
        offlineEngine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
        pocketVoice: PocketVoicePersona = PocketVoicePersona.BRIA,
        kittenVoice: KittenVoicePersona = KittenVoicePersona.BELLA
    ) {
        BookAudioProcessor.startKokoroBookProcessing(
            context = context,
            bookId = bookId,
            kokoroVoice = kokoroVoice,
            expressiveness = expressiveness,
            baseSpeed = baseSpeed,
            onlyChapterIndex = onlyChapterIndex,
            enabledTones = enabledTones,
            startChapterIndex = book.value?.currentChapterIndex ?: 0,
            maxChaptersAhead = maxChaptersAhead,
            offlineEngine = offlineEngine,
            pocketVoice = pocketVoice,
            kittenVoice = kittenVoice
        )
    }

    fun pauseBookProcessing() {
        BookAudioProcessor.pauseProcessing(bookId)
    }

    fun dismissProcessingBanner() {
        BookAudioProcessor.dismissMessage(bookId)
    }

    fun deleteStoredChapterTrack(chapterIndex: Int) {
        viewModelScope.launch {
            libraryRepo.deleteChapterTrack(bookId, chapterIndex)
        }
    }

    fun saveBookmark(chapterIndex: Int, chapterTitle: String, paragraphIndex: Int, text: String, emotion: String) {
        val title = book.value?.title ?: return
        viewModelScope.launch {
            libraryRepo.addBookmark(
                BookmarkEntity(
                    bookId = bookId,
                    bookTitle = title,
                    chapterIndex = chapterIndex,
                    chapterTitle = chapterTitle,
                    paragraphIndex = paragraphIndex,
                    snippet = text.take(180).trim(),
                    emotionTag = emotion
                )
            )
        }
    }

    fun analyzeParagraphWithAi(
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels
    ) {
        viewModelScope.launch {
            _analyzingParagraph.value = paragraphIndex
            _inspectedError.value = null
            val previousEmotion = chapterProsody.value[paragraphIndex - 1]?.emotion
            val result = aiEngine.analyzeProsody(
                bookId = bookId,
                chapterIndex = chapterIndex,
                paragraphIndex = paragraphIndex,
                text = text,
                previousEmotion = previousEmotion,
                enabledTones = enabledTones
            )
            result.fold(
                onSuccess = { analyzed ->
                    val existing = libraryRepo.getProsodySegment(bookId, chapterIndex, paragraphIndex)
                    libraryRepo.upsertProsodySegment(
                        analyzed.copy(
                            cachedAudioPath = existing?.cachedAudioPath,
                            cachedVoiceId = existing?.cachedVoiceId
                        )
                    )
                },
                onFailure = { error ->
                    val existing = libraryRepo.getProsodySegment(bookId, chapterIndex, paragraphIndex)
                    if (existing == null) {
                        libraryRepo.upsertProsodySegment(
                            HeuristicProsodyAnalyzer.analyze(
                                bookId = bookId,
                                chapterIndex = chapterIndex,
                                paragraphIndex = paragraphIndex,
                                text = text,
                                enabledTones = enabledTones
                            )
                        )
                    }
                    _inspectedError.value = GeminiAiSupport.classifyFailure(error).userMessage
                }
            )
            _analyzingParagraph.value = null
        }
    }

    fun clearInspectedError() {
        _inspectedError.value = null
    }

    class Factory(
        private val bookId: Long,
        private val libraryRepo: LibraryRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(bookId, libraryRepo) as T
        }
    }
}
