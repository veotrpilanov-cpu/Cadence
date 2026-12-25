package com.example.ai

import android.content.Context
import com.example.data.OfflineNeuralEngine
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Verified Kokoro-82M INT8 model pack hosted by k2-fsa/sherpa-onnx (~132 MB compressed archive).
 * Provides multiple warm US/UK English narrator voices in one shared voices.bin file.
 */
object KokoroModelSpec : OfflineModelPackSpec {
    const val MODEL_DIR_NAME = "kokoro-int8-multi-lang-v1_0"
    const val DOWNLOAD_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2"
    const val ESTIMATED_ARCHIVE_BYTES = 138_000_000L

    override val dirName: String get() = MODEL_DIR_NAME
    override val displayName: String get() = "Kokoro voice pack"
    override val downloadUrl: String get() = DOWNLOAD_URL
    override val estimatedArchiveBytes: Long get() = ESTIMATED_ARCHIVE_BYTES
    override val archiveFileName: String get() = "kokoro_pack.tar.bz2.part"

    private val requiredMinSizes = mapOf(
        "model.int8.onnx" to 10_000_000L, // official file is ~114 MB
        "voices.bin" to 1_000_000L,       // official file is ~28 MB
        "tokens.txt" to 100L              // official file is 687 bytes
    )

    override fun shouldExtractEntry(relativePath: String): Boolean {
        val norm = relativePath.trimStart('/', '\\').replace('\\', '/')
        if (norm.isBlank() || norm.contains("..")) return false
        return norm == "model.int8.onnx" ||
            norm == "voices.bin" ||
            norm == "tokens.txt" ||
            norm == "lexicon-us-en.txt" ||
            norm == "lexicon-gb-en.txt" ||
            norm.startsWith("espeak-ng-data/")
    }

    /**
     * Returns null when [modelDir] contains a valid extracted Kokoro voice pack,
     * or a short diagnostic reason otherwise.
     */
    override fun validateModelDirectory(modelDir: File): String? {
        if (!modelDir.exists() || !modelDir.isDirectory) return "Model directory is missing"
        for ((name, minBytes) in requiredMinSizes) {
            val f = File(modelDir, name)
            if (!f.exists() || !f.isFile) return "Missing $name"
            if (f.length() < minBytes) return "$name is incomplete (${f.length()} bytes)"
        }
        val espeakDir = File(modelDir, "espeak-ng-data")
        if (!espeakDir.exists() || !espeakDir.isDirectory || espeakDir.listFiles().isNullOrEmpty()) {
            return "Missing espeak-ng-data files"
        }
        return null
    }
}

sealed interface KokoroModelState {
    data object NotDownloaded : KokoroModelState
    data class Downloading(
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : KokoroModelState

    data class Extracting(val filesExtracted: Int) : KokoroModelState
    data class Ready(val sizeBytes: Long) : KokoroModelState
    data class Error(val message: String) : KokoroModelState
}

/**
 * Manages on-demand download, safe extraction, status tracking, and deletion of the offline
 * Kokoro-82M INT8 voice pack inside app-private internal storage.
 */
object KokoroModelManager {
    private val delegate = OfflineModelPackManager(
        spec = KokoroModelSpec,
        rootFolderName = "kokoro_models",
        engineType = OfflineNeuralEngine.KOKORO
    )

    val state: StateFlow<KokoroModelState> get() = delegate.state

    fun modelRootDir(context: Context): File = delegate.modelRootDir(context)

    fun modelDir(context: Context): File = delegate.modelDir(context)

    fun isReady(context: Context): Boolean = delegate.isReady(context)

    fun refreshState(context: Context) = delegate.refreshState(context)

    fun startDownload(context: Context) = delegate.startDownload(context)

    fun cancelDownload(context: Context) = delegate.cancelDownload(context)

    suspend fun deleteModel(context: Context) = delegate.deleteModel(context)
}
