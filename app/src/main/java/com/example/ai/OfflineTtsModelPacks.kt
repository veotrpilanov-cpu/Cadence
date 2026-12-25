package com.example.ai

import android.content.Context
import android.util.Log
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

private const val PACK_TAG = "OfflineTtsModelPacks"

interface OfflineModelPackSpec {
    val dirName: String
    val displayName: String
    val downloadUrl: String
    val estimatedArchiveBytes: Long
    val archiveFileName: String

    /** Optional extra files fetched after extracting the base archive (filename -> url to minBytes). */
    val requiredSupplementalFiles: Map<String, Pair<String, Long>> get() = emptyMap()

    fun shouldExtractEntry(relativePath: String): Boolean
    fun validateModelDirectory(modelDir: File): String?

    /** True when the base archive files are already present (even if a supplemental file is still missing). */
    fun hasBaseFilesReady(modelDir: File): Boolean = validateModelDirectory(modelDir) == null

    fun isModelDirectoryReady(modelDir: File): Boolean =
        validateModelDirectory(modelDir) == null

    fun isSafeExtractTarget(rootDir: File, targetFile: File): Boolean {
        val rootCanonical = rootDir.canonicalPath.let {
            if (it.endsWith(File.separator)) it else "$it${File.separator}"
        }
        return targetFile.canonicalPath.startsWith(rootCanonical)
    }
}

/**
 * Kyutai Pocket TTS INT8 (~100M continuous flow-matched audio LM) exported by k2-fsa/sherpa-onnx.
 * Uses only approved bundled reference audio clips inside test_wavs/ (no open voice cloning).
 */
object PocketModelSpec : OfflineModelPackSpec {
    override val dirName: String = "sherpa-onnx-pocket-tts-int8-2026-01-26"
    override val displayName: String = "Kyutai Pocket TTS"
    override val downloadUrl: String =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-pocket-tts-int8-2026-01-26.tar.bz2"
    override val estimatedArchiveBytes: Long = 178_000_000L
    override val archiveFileName: String = "pocket_tts_pack.tar.bz2.part"

    private val requiredMinSizes = mapOf(
        "lm_flow.int8.onnx" to 100_000L,
        "lm_main.int8.onnx" to 1_000_000L,
        "encoder.onnx" to 500_000L,
        "decoder.int8.onnx" to 500_000L,
        "text_conditioner.onnx" to 100_000L,
        "vocab.json" to 100L,
        "token_scores.json" to 100L
    )

    override fun shouldExtractEntry(relativePath: String): Boolean {
        val norm = relativePath.trimStart('/', '\\').replace('\\', '/')
        if (norm.isBlank() || norm.contains("..")) return false
        return norm in requiredMinSizes.keys ||
            (norm.startsWith("test_wavs/") && norm.endsWith(".wav", ignoreCase = true)) ||
            norm == "test_wavs/"
    }

    override fun validateModelDirectory(modelDir: File): String? {
        if (!modelDir.exists() || !modelDir.isDirectory) return "Model directory is missing"
        for ((name, minBytes) in requiredMinSizes) {
            val f = File(modelDir, name)
            if (!f.exists() || !f.isFile) return "Missing $name"
            if (f.length() < minBytes) return "$name is incomplete (${f.length()} bytes)"
        }
        val testWavsDir = File(modelDir, "test_wavs")
        val hasValidRefWav = testWavsDir.isDirectory && testWavsDir.listFiles()?.any {
            it.isFile && it.extension.equals("wav", ignoreCase = true) && it.length() > 1_000L
        } == true
        if (!hasValidRefWav) return "Missing bundled reference voice WAV"
        return null
    }

    fun resolveReferenceWav(modelDir: File, persona: PocketVoicePersona): File? {
        val preferred = File(modelDir, persona.relativeWavPath)
        if (preferred.isFile && preferred.length() > 1_000L) return preferred
        val fallbackBria = File(modelDir, PocketVoicePersona.BRIA.relativeWavPath)
        if (fallbackBria.isFile && fallbackBria.length() > 1_000L) return fallbackBria
        return File(modelDir, "test_wavs").listFiles()
            ?.filter { it.isFile && it.extension.equals("wav", ignoreCase = true) && it.length() > 1_000L }
            ?.maxByOrNull { it.length() }
    }
}

/**
 * Kitten TTS Nano FP16 (~15M params, ~24 MB model / ~42 MB archive) exported by k2-fsa/sherpa-onnx.
 * In sherpa-onnx >= 2.0.0, espeak-ng-data is deprecated/ignored and lexicon-en-us.txt is required.
 */
object KittenModelSpec : OfflineModelPackSpec {
    const val LEXICON_FILE_NAME = "lexicon-en-us.txt"
    const val LEXICON_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/lexicon-en-us.txt"
    const val LEXICON_MIN_BYTES = 100_000L

    override val dirName: String = "kitten-nano-en-v0_1-fp16"
    override val displayName: String = "Kitten TTS Nano"
    override val downloadUrl: String =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_1-fp16.tar.bz2"
    override val estimatedArchiveBytes: Long = 50_000_000L
    override val archiveFileName: String = "kitten_nano_pack.tar.bz2.part"

    private val requiredMinSizes = mapOf(
        "model.fp16.onnx" to 5_000_000L, // official file is ~23.8 MB
        "voices.bin" to 1_000L,          // official file is ~8.2 KB
        "tokens.txt" to 100L             // official file is ~1.06 KB
    )

    override val requiredSupplementalFiles: Map<String, Pair<String, Long>> = mapOf(
        LEXICON_FILE_NAME to (LEXICON_URL to LEXICON_MIN_BYTES)
    )

    override fun shouldExtractEntry(relativePath: String): Boolean {
        val norm = relativePath.trimStart('/', '\\').replace('\\', '/')
        if (norm.isBlank() || norm.contains("..")) return false
        return norm in requiredMinSizes.keys || norm.startsWith("espeak-ng-data/")
    }

    fun validateBaseFiles(modelDir: File): String? {
        if (!modelDir.exists() || !modelDir.isDirectory) return "Model directory is missing"
        for ((name, minBytes) in requiredMinSizes) {
            val f = File(modelDir, name)
            if (!f.exists() || !f.isFile) return "Missing $name"
            if (f.length() < minBytes) return "$name is incomplete (${f.length()} bytes)"
        }
        return null
    }

    override fun hasBaseFilesReady(modelDir: File): Boolean = validateBaseFiles(modelDir) == null

    override fun validateModelDirectory(modelDir: File): String? {
        validateBaseFiles(modelDir)?.let { return it }
        val lexiconFile = File(modelDir, LEXICON_FILE_NAME)
        if (!lexiconFile.exists() || !lexiconFile.isFile) {
            return "Missing $LEXICON_FILE_NAME"
        }
        if (lexiconFile.length() < LEXICON_MIN_BYTES) {
            return "$LEXICON_FILE_NAME is incomplete (${lexiconFile.length()} bytes)"
        }
        return null
    }
}

/**
 * Shared downloader & safe .tar.bz2 extractor reused by Kokoro, Kyutai Pocket, and Kitten managers.
 */
object OfflineModelPackDownloader {
    suspend fun downloadWithRedirects(
        urlString: String,
        outFile: File,
        packName: String,
        onProgress: (Long, Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        var currentUrl = urlString
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (redirects < 6) {
                val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 45_000
                    setRequestProperty("User-Agent", "CadenceReader-Android")
                }
                conn = connection
                val code = connection.responseCode
                if (code in 300..399) {
                    val loc = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect missing Location header.")
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    connection.disconnect()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Server returned HTTP $code while downloading $packName.")
                }

                val totalBytes = connection.contentLengthLong
                var downloaded = 0L
                var lastEmit = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                lastEmit = now
                                onProgress(downloaded, totalBytes)
                            }
                        }
                    }
                }
                onProgress(downloaded, totalBytes)
                return@withContext
            }
            throw IllegalStateException("Too many redirects while downloading $packName.")
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun extractTarBz2(
        archiveFile: File,
        destDir: File,
        spec: OfflineModelPackSpec,
        onFileExtracted: (Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        var count = 0
        val prefix = "${spec.dirName}/"
        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis, 64 * 1024).use { bis ->
                BZip2CompressorInputStream(bis, true).use { bzis ->
                    TarArchiveInputStream(bzis).use { tis ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val entry = tis.nextEntry ?: break
                            val rawName = entry.name.replace('\\', '/').removePrefix("./")
                            val relative = when {
                                rawName.startsWith(prefix) -> rawName.removePrefix(prefix)
                                rawName.contains('/') -> rawName.substringAfter('/')
                                else -> rawName
                            }
                            if (!spec.shouldExtractEntry(relative)) continue

                            val outFile = File(destDir, relative)
                            if (!spec.isSafeExtractTarget(destDir, outFile)) {
                                throw SecurityException("Unsafe archive entry path blocked: $relative")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                                continue
                            }
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { out ->
                                while (true) {
                                    ensureActive()
                                    val read = tis.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                }
                            }
                            count++
                            if (count % 10 == 0) onFileExtracted(count)
                        }
                    }
                }
            }
        }
        onFileExtracted(count)
    }

    fun computeDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}

class OfflineModelPackManager(
    val spec: OfflineModelPackSpec,
    private val rootFolderName: String,
    private val engineType: OfflineNeuralEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow<KokoroModelState>(KokoroModelState.NotDownloaded)
    val state: StateFlow<KokoroModelState> = _state.asStateFlow()

    fun modelRootDir(context: Context): File =
        File(context.applicationContext.filesDir, rootFolderName).apply { mkdirs() }

    fun modelDir(context: Context): File =
        File(modelRootDir(context), spec.dirName)

    fun isReady(context: Context): Boolean =
        spec.isModelDirectoryReady(modelDir(context))

    fun refreshState(context: Context) {
        if (downloadJob?.isActive == true) return
        val dir = modelDir(context)
        _state.value = if (spec.isModelDirectoryReady(dir)) {
            KokoroModelState.Ready(OfflineModelPackDownloader.computeDirectorySize(dir))
        } else {
            KokoroModelState.NotDownloaded
        }
    }

    /**
     * Fetches any missing supplemental files (e.g. Kitten's lexicon-en-us.txt) into an existing
     * directory that already holds the base model archive files.
     */
    suspend fun ensureSupplementalFiles(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val targetDir = modelDir(appContext)
        if (spec.isModelDirectoryReady(targetDir)) return@withContext Result.success(Unit)
        if (!spec.hasBaseFilesReady(targetDir)) {
            return@withContext Result.failure(
                IllegalStateException("${spec.displayName} voice pack is not downloaded.")
            )
        }
        return@withContext runCatching {
            downloadMissingSupplementalFiles(targetDir)
            val err = spec.validateModelDirectory(targetDir)
            if (err != null) {
                throw IllegalStateException("${spec.displayName} setup incomplete ($err).")
            }
            refreshState(appContext)
        }.onFailure { err ->
            Log.e(PACK_TAG, "Failed fetching supplemental files for ${spec.displayName}", err)
            refreshState(appContext)
        }
    }

    private suspend fun downloadMissingSupplementalFiles(destDir: File) {
        for ((fileName, urlAndMin) in spec.requiredSupplementalFiles) {
            val (url, minBytes) = urlAndMin
            val destFile = File(destDir, fileName)
            if (destFile.isFile && destFile.length() >= minBytes) continue
            destFile.parentFile?.mkdirs()
            val tmpFile = File(destDir, "$fileName.part")
            try {
                OfflineModelPackDownloader.downloadWithRedirects(
                    urlString = url,
                    outFile = tmpFile,
                    packName = "${spec.displayName} ($fileName)"
                ) { downloaded, total ->
                    val denom = if (total > 0L) total else 6_200_000L
                    val frac = (downloaded.toFloat() / denom.toFloat()).coerceIn(0f, 0.99f)
                    _state.value = KokoroModelState.Downloading(frac, downloaded, denom)
                }
                if (tmpFile.length() < minBytes) {
                    throw IllegalStateException("Downloaded $fileName is incomplete (${tmpFile.length()} bytes).")
                }
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
        }
    }

    fun startDownload(context: Context) {
        if (downloadJob?.isActive == true) return
        val appContext = context.applicationContext
        val rootDir = modelRootDir(appContext)
        val targetDir = modelDir(appContext)

        if (spec.isModelDirectoryReady(targetDir)) {
            _state.value = KokoroModelState.Ready(OfflineModelPackDownloader.computeDirectorySize(targetDir))
            return
        }

        // Fast upgrade path: if the base model files already exist and only a supplemental file
        // (such as Kitten's lexicon-en-us.txt) is missing, fetch just that file directly.
        if (spec.requiredSupplementalFiles.isNotEmpty() && spec.hasBaseFilesReady(targetDir)) {
            downloadJob = scope.launch {
                try {
                    _state.value = KokoroModelState.Downloading(0f, 0L, 6_200_000L)
                    downloadMissingSupplementalFiles(targetDir)
                    val validationError = spec.validateModelDirectory(targetDir)
                    if (validationError != null) {
                        throw IllegalStateException("Voice pack setup incomplete ($validationError). Please try again.")
                    }
                    _state.value = KokoroModelState.Ready(OfflineModelPackDownloader.computeDirectorySize(targetDir))
                } catch (e: CancellationException) {
                    refreshState(appContext)
                    throw e
                } catch (e: Exception) {
                    Log.e(PACK_TAG, "${spec.displayName} lexicon upgrade failed", e)
                    _state.value = KokoroModelState.Error(
                        e.localizedMessage?.take(120) ?: "Failed to update ${spec.displayName}."
                    )
                }
            }
            return
        }

        downloadJob = scope.launch {
            val archiveFile = File(rootDir, spec.archiveFileName)
            val stagingDir = File(rootDir, "${spec.dirName}.tmp")
            try {
                _state.value = KokoroModelState.Downloading(0f, 0L, spec.estimatedArchiveBytes)
                OfflineModelPackDownloader.downloadWithRedirects(
                    urlString = spec.downloadUrl,
                    outFile = archiveFile,
                    packName = spec.displayName
                ) { downloaded, total ->
                    val denom = if (total > 0L) total else spec.estimatedArchiveBytes
                    val frac = (downloaded.toFloat() / denom.toFloat()).coerceIn(0f, 0.99f)
                    _state.value = KokoroModelState.Downloading(frac, downloaded, denom)
                }

                ensureActive()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                _state.value = KokoroModelState.Extracting(0)
                OfflineModelPackDownloader.extractTarBz2(archiveFile, stagingDir, spec) { count ->
                    _state.value = KokoroModelState.Extracting(count)
                }

                if (spec.requiredSupplementalFiles.isNotEmpty()) {
                    ensureActive()
                    downloadMissingSupplementalFiles(stagingDir)
                }

                ensureActive()
                val validationError = spec.validateModelDirectory(stagingDir)
                if (validationError != null) {
                    throw IllegalStateException("Downloaded voice pack appears incomplete ($validationError). Please try again.")
                }

                if (targetDir.exists()) targetDir.deleteRecursively()
                if (!stagingDir.renameTo(targetDir)) {
                    stagingDir.copyRecursively(targetDir, overwrite = true)
                    stagingDir.deleteRecursively()
                }
                archiveFile.delete()

                val sizeBytes = OfflineModelPackDownloader.computeDirectorySize(targetDir)
                _state.value = KokoroModelState.Ready(sizeBytes)
            } catch (e: CancellationException) {
                archiveFile.delete()
                stagingDir.deleteRecursively()
                refreshState(appContext)
                throw e
            } catch (e: Exception) {
                Log.e(PACK_TAG, "${spec.displayName} download failed", e)
                archiveFile.delete()
                stagingDir.deleteRecursively()
                _state.value = KokoroModelState.Error(
                    e.localizedMessage?.take(120) ?: "Failed to download ${spec.displayName}."
                )
            }
        }
    }

    fun cancelDownload(context: Context) {
        downloadJob?.cancel()
        downloadJob = null
        refreshState(context)
    }

    suspend fun deleteModel(context: Context) = withContext(Dispatchers.IO) {
        downloadJob?.cancel()
        downloadJob = null
        KokoroTtsEngine.shared.releaseIfEngine(engineType)
        val dir = modelDir(context)
        if (dir.exists()) dir.deleteRecursively()
        val tmp = File(modelRootDir(context), "${spec.dirName}.tmp")
        if (tmp.exists()) tmp.deleteRecursively()
        val part = File(modelRootDir(context), spec.archiveFileName)
        if (part.exists()) part.delete()
        _state.value = KokoroModelState.NotDownloaded
    }
}

object PocketModelManager {
    private val delegate = OfflineModelPackManager(
        spec = PocketModelSpec,
        rootFolderName = "offline_tts_models",
        engineType = OfflineNeuralEngine.POCKET
    )
    val state: StateFlow<KokoroModelState> get() = delegate.state
    fun modelDir(context: Context): File = delegate.modelDir(context)
    fun isReady(context: Context): Boolean = delegate.isReady(context)
    fun refreshState(context: Context) = delegate.refreshState(context)
    fun startDownload(context: Context) = delegate.startDownload(context)
    fun cancelDownload(context: Context) = delegate.cancelDownload(context)
    suspend fun deleteModel(context: Context) = delegate.deleteModel(context)

    fun availableVoices(context: Context): List<PocketVoicePersona> {
        val dir = modelDir(context)
        val present = PocketVoicePersona.entries.filter {
            File(dir, it.relativeWavPath).let { f -> f.isFile && f.length() > 1_000L }
        }
        return present.ifEmpty { listOf(PocketVoicePersona.BRIA) }
    }
}

object KittenModelManager {
    private val delegate = OfflineModelPackManager(
        spec = KittenModelSpec,
        rootFolderName = "offline_tts_models",
        engineType = OfflineNeuralEngine.KITTEN
    )
    val state: StateFlow<KokoroModelState> get() = delegate.state
    fun modelDir(context: Context): File = delegate.modelDir(context)
    fun isReady(context: Context): Boolean = delegate.isReady(context)
    fun hasBaseFilesReady(context: Context): Boolean = KittenModelSpec.hasBaseFilesReady(modelDir(context))
    suspend fun ensureLexiconReady(context: Context): Result<Unit> = delegate.ensureSupplementalFiles(context)
    fun refreshState(context: Context) = delegate.refreshState(context)
    fun startDownload(context: Context) = delegate.startDownload(context)
    fun cancelDownload(context: Context) = delegate.cancelDownload(context)
    suspend fun deleteModel(context: Context) = delegate.deleteModel(context)
}

object OfflineModelRegistry {
    fun isEngineReady(context: Context, engine: OfflineNeuralEngine): Boolean = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.isReady(context)
        OfflineNeuralEngine.POCKET -> PocketModelManager.isReady(context)
        OfflineNeuralEngine.KITTEN -> KittenModelManager.isReady(context)
    }

    fun modelDirFor(context: Context, engine: OfflineNeuralEngine): File = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.modelDir(context)
        OfflineNeuralEngine.POCKET -> PocketModelManager.modelDir(context)
        OfflineNeuralEngine.KITTEN -> KittenModelManager.modelDir(context)
    }

    fun stateFlowFor(engine: OfflineNeuralEngine): StateFlow<KokoroModelState> = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.state
        OfflineNeuralEngine.POCKET -> PocketModelManager.state
        OfflineNeuralEngine.KITTEN -> KittenModelManager.state
    }

    fun refreshAll(context: Context) {
        KokoroModelManager.refreshState(context)
        PocketModelManager.refreshState(context)
        KittenModelManager.refreshState(context)
    }

    fun startDownload(context: Context, engine: OfflineNeuralEngine) = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.startDownload(context)
        OfflineNeuralEngine.POCKET -> PocketModelManager.startDownload(context)
        OfflineNeuralEngine.KITTEN -> KittenModelManager.startDownload(context)
    }

    fun cancelDownload(context: Context, engine: OfflineNeuralEngine) = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.cancelDownload(context)
        OfflineNeuralEngine.POCKET -> PocketModelManager.cancelDownload(context)
        OfflineNeuralEngine.KITTEN -> KittenModelManager.cancelDownload(context)
    }

    suspend fun deleteModel(context: Context, engine: OfflineNeuralEngine) = when (engine) {
        OfflineNeuralEngine.KOKORO -> KokoroModelManager.deleteModel(context)
        OfflineNeuralEngine.POCKET -> PocketModelManager.deleteModel(context)
        OfflineNeuralEngine.KITTEN -> KittenModelManager.deleteModel(context)
    }
}
