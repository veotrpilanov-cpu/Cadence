package com.example

import android.app.Application
import com.example.data.CadenceDatabase
import com.example.data.LibraryRepository
import com.example.data.PreferencesRepository
import com.example.narration.BookAudioProcessor

class CadenceApplication : Application() {
    val database: CadenceDatabase by lazy { CadenceDatabase.getInstance(this) }
    val libraryRepository: LibraryRepository by lazy { LibraryRepository(this, database) }
    val preferencesRepository: PreferencesRepository by lazy { PreferencesRepository(this) }

    override fun onCreate() {
        super.onCreate()
        BookAudioProcessor.attachContext(this)
    }
}
