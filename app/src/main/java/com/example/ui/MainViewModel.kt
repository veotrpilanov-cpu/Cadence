package com.example.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.ai.NarrationTone
import com.example.ai.PocketSpeedProfile
import com.example.data.BookEntity
import com.example.data.BookmarkEntity
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.LibraryRepository
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.PreferencesRepository
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import com.example.narration.BookAudioProcessor
import com.example.narration.BookProcessingState
import com.example.ui.theme.ReadingTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface ImportUiState {
    data object Idle : ImportUiState
    data class Importing(val message: String) : ImportUiState
    data class Success(val book: BookEntity) : ImportUiState
    data class Error(val message: String) : ImportUiState
}

class MainViewModel(
    private val libraryRepo: LibraryRepository,
    private val prefsRepo: PreferencesRepository
) : ViewModel() {

    val books: StateFlow<List<BookEntity>> = libraryRepo.observeBooks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val storedTrackCounts: StateFlow<Map<Long, Int>> =
        MutableStateFlow<Map<Long, Int>>(emptyMap()).also { out ->
            viewModelScope.launch {
                libraryRepo.observeAllChapterTracks().collect { list ->
                    out.value = list.groupingBy { it.bookId }.eachCount()
                }
            }
        }

    val bookmarks: StateFlow<List<BookmarkEntity>> = libraryRepo.observeAllBookmarks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val preferences: StateFlow<ReaderPreferences> = prefsRepo.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ReaderPreferences())

    private val _importState = MutableStateFlow<ImportUiState>(ImportUiState.Idle)
    val importState: StateFlow<ImportUiState> = _importState.asStateFlow()

    val processingStates: StateFlow<Map<Long, BookProcessingState>> = BookAudioProcessor.states

    private val _cacheSizeBytes = MutableStateFlow(0L)
    val cacheSizeBytes: StateFlow<Long> = _cacheSizeBytes.asStateFlow()

    init {
        refreshCacheSize()
    }

    fun importBook(uri: Uri, onImported: ((BookEntity) -> Unit)? = null) {
        viewModelScope.launch {
            _importState.value = ImportUiState.Importing("Reading and structuring chapters…")
            val result = libraryRepo.importBookFromUri(uri)
            _importState.value = result.fold(
                onSuccess = { book ->
                    onImported?.invoke(book)
                    ImportUiState.Success(book)
                },
                onFailure = { ImportUiState.Error(it.localizedMessage ?: "Failed to import book.") }
            )
        }
    }

    fun pauseBookProcessing(bookId: Long) {
        BookAudioProcessor.pauseProcessing(bookId)
    }

    fun clearImportState() {
        _importState.value = ImportUiState.Idle
    }

    fun deleteBook(bookId: Long) {
        viewModelScope.launch {
            libraryRepo.deleteBook(bookId)
            refreshCacheSize()
        }
    }

    fun deleteBookmark(bookmarkId: Long) {
        viewModelScope.launch {
            libraryRepo.deleteBookmark(bookmarkId)
        }
    }

    fun refreshCacheSize() {
        viewModelScope.launch {
            _cacheSizeBytes.value = libraryRepo.getAudioCacheSizeBytes()
        }
    }

    fun clearAudioCache() {
        viewModelScope.launch {
            libraryRepo.clearAudioCache()
            refreshCacheSize()
        }
    }

    fun setTheme(theme: ReadingTheme) = viewModelScope.launch { prefsRepo.setTheme(theme) }
    fun setFontSize(sizeSp: Float) = viewModelScope.launch { prefsRepo.setFontSize(sizeSp) }
    fun setLineHeight(mult: Float) = viewModelScope.launch { prefsRepo.setLineHeight(mult) }
    fun setMargin(marginDp: Float) = viewModelScope.launch { prefsRepo.setMargin(marginDp) }
    fun setVoiceMode(mode: VoiceMode) = viewModelScope.launch { prefsRepo.setVoiceMode(mode) }
    fun setGeminiVoice(persona: GeminiVoicePersona) = viewModelScope.launch { prefsRepo.setGeminiVoice(persona) }
    fun setKokoroVoice(persona: KokoroVoicePersona) = viewModelScope.launch { prefsRepo.setKokoroVoice(persona) }
    fun setOfflineNeuralEngine(engine: OfflineNeuralEngine) = viewModelScope.launch { prefsRepo.setOfflineNeuralEngine(engine) }
    fun setPocketVoice(persona: PocketVoicePersona) = viewModelScope.launch { prefsRepo.setPocketVoice(persona) }
    fun setPocketSpeedProfile(profile: PocketSpeedProfile) = viewModelScope.launch { prefsRepo.setPocketSpeedProfile(profile) }
    fun setKittenVoice(persona: KittenVoicePersona) = viewModelScope.launch { prefsRepo.setKittenVoice(persona) }
    fun setSpeed(speed: Float) = viewModelScope.launch { prefsRepo.setSpeed(speed) }
    fun setExpressiveness(level: ExpressivenessLevel) = viewModelScope.launch { prefsRepo.setExpressiveness(level) }
    fun setProsodyLens(enabled: Boolean) = viewModelScope.launch { prefsRepo.setProsodyLens(enabled) }
    fun setAutoScroll(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAutoScroll(enabled) }
    fun setSinglePassLiveProsody(enabled: Boolean) = viewModelScope.launch { prefsRepo.setSinglePassLiveProsody(enabled) }
    fun setAllowAndroidTtsFallback(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAllowAndroidTtsFallback(enabled) }
    fun setAutoProcessWithKokoroOnImport(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAutoProcessWithKokoroOnImport(enabled) }
    fun toggleTone(tone: NarrationTone) = viewModelScope.launch { prefsRepo.toggleTone(tone) }

    class Factory(
        private val libraryRepo: LibraryRepository,
        private val prefsRepo: PreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(libraryRepo, prefsRepo) as T
        }
    }
}
