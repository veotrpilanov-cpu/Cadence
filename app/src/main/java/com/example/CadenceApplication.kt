package com.example

import android.app.Application
import com.example.ai.KokoroTtsEngine
import com.example.data.CadenceDatabase
import com.example.data.LibraryRepository
import com.example.data.PreferencesRepository
import com.example.narration.BookAudioProcessor
import com.example.narration.NarrationController

class CadenceApplication : Application() {
    val database: CadenceDatabase by lazy { CadenceDatabase.getInstance(this) }
    val libraryRepository: LibraryRepository by lazy { LibraryRepository(this, database) }
    val preferencesRepository: PreferencesRepository by lazy { PreferencesRepository(this) }

    override fun onCreate() {
        super.onCreate()
        BookAudioProcessor.attachContext(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        KokoroTtsEngine.shared.onTrimMemory(
            level = level,
            isPlaybackPaused = !NarrationController.state.value.isPlaying
        )
    }
}
