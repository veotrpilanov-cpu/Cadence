package com.example.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.ai.NarrationTone
import com.example.ai.PocketSpeedProfile
import com.example.ui.theme.ReadingTheme

enum class BookFormat(val extension: String, val label: String) {
    EPUB("epub", "EPUB"),
    PDF("pdf", "PDF"),
    TXT("txt", "TXT"),
    MD("md", "MD");

    companion object {
        fun fromExtensionOrMime(fileName: String, mimeType: String?): BookFormat {
            val lowerName = fileName.lowercase()
            return when {
                lowerName.endsWith(".epub") || mimeType == "application/epub+zip" -> EPUB
                lowerName.endsWith(".pdf") || mimeType == "application/pdf" -> PDF
                lowerName.endsWith(".md") || lowerName.endsWith(".markdown") || mimeType == "text/markdown" -> MD
                else -> TXT
            }
        }
    }
}

enum class VoiceMode(val label: String, val subtitle: String) {
    HYBRID_AI("Expressive AI", "Gemini prosody + speech (uses offline neural or fallback if offline)"),
    LOCAL_NEURAL("Offline Neural", "On-device neural narrator (Kokoro, Pocket, or Kitten)"),
    OFFLINE_TTS("Android TTS", "Built-in device speech with dynamic prosody")
}

enum class OfflineNeuralEngine(
    val displayName: String,
    val badge: String,
    val summary: String,
    val sizeLabel: String
) {
    KOKORO(
        displayName = "Kokoro-82M",
        badge = "Balanced",
        summary = "Warm US & UK audiobook narrators",
        sizeLabel = "~132 MB"
    ),
    POCKET(
        displayName = "Kyutai Pocket",
        badge = "Expressive",
        summary = "Natural flow-matched storytelling voice",
        sizeLabel = "~170 MB"
    ),
    KITTEN(
        displayName = "Kitten Nano",
        badge = "Fastest",
        summary = "Ultra-light 15M CPU model · 8 voices",
        sizeLabel = "~42 MB"
    )
}

enum class ExpressivenessLevel(val label: String, val intensityFactor: Float) {
    SUBTLE("Subtle", 0.6f),
    BALANCED("Balanced", 1.0f),
    DRAMATIC("Dramatic", 1.45f)
}

enum class GeminiVoicePersona(val voiceId: String, val displayName: String, val descriptor: String) {
    KORE("Kore", "Kore", "Warm & poised storyteller"),
    CHARON("Charon", "Charon", "Deep & resonant narrator"),
    AOEDE("Aoede", "Aoede", "Lyrical & intimate cadence"),
    FENRIR("Fenrir", "Fenrir", "Crisp & expressive drama"),
    ZEPHYR("Zephyr", "Zephyr", "Bright & conversational"),
    PUCK("Puck", "Puck", "Lively & nimble wit")
}

/**
 * Verified English narrator speaker IDs from k2-fsa/sherpa-onnx kokoro-int8-multi-lang-v1_0.
 */
enum class KokoroVoicePersona(
    val speakerId: Int,
    val displayName: String,
    val descriptor: String,
    val isBritish: Boolean = false
) {
    HEART(3, "Heart", "Warm US female", isBritish = false),
    BELLA(2, "Bella", "Clear US female", isBritish = false),
    MICHAEL(16, "Michael", "Warm US male", isBritish = false),
    EMMA(21, "Emma", "Classic UK female", isBritish = true),
    FABLE(25, "Fable", "Storyteller UK male", isBritish = true),
    GEORGE(26, "George", "Classic UK male", isBritish = true)
}

/**
 * Bundled reference clips inside sherpa-onnx-pocket-tts-int8-2026-01-26/test_wavs/.
 * Uses approved bundled narrator clips only (no user-uploaded voice cloning).
 */
enum class PocketVoicePersona(
    val relativeWavPath: String,
    val displayName: String,
    val descriptor: String
) {
    BRIA("test_wavs/bria.wav", "Bria", "Calm expressive female"),
    FRENCH_ACCENT("test_wavs/frenchAccent.wav", "Claire", "French-accented narrator")
}

/**
 * Verified English speaker IDs from k2-fsa/sherpa-onnx kitten-nano-en-v0_1-fp16.
 * 0=expr-voice-2-m, 1=expr-voice-2-f, 2=expr-voice-3-m, 3=expr-voice-3-f,
 * 4=expr-voice-4-m, 5=expr-voice-4-f, 6=expr-voice-5-m, 7=expr-voice-5-f.
 */
enum class KittenVoicePersona(
    val speakerId: Int,
    val displayName: String,
    val descriptor: String
) {
    BELLA(1, "Bella", "Warm alto female"),
    JASPER(0, "Jasper", "Casual mid-range male"),
    LUNA(3, "Luna", "Bright soprano female"),
    BRUNO(2, "Bruno", "Confident baritone male"),
    ROSIE(5, "Rosie", "Playful expressive female"),
    HUGO(4, "Hugo", "Focused tenor male"),
    KIKI(7, "Kiki", "Animated female"),
    LEO(6, "Leo", "Smooth deep male")
}

@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val author: String,
    val format: String, // BookFormat.name
    val coverColorHex: Long,
    val chapterCount: Int = 0,
    val totalParagraphs: Int = 0,
    val currentChapterIndex: Int = 0,
    val currentParagraphIndex: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val lastReadAt: Long = System.currentTimeMillis(),
    val fileSizeBytes: Long = 0L
) {
    val bookFormat: BookFormat
        get() = runCatching { BookFormat.valueOf(format) }.getOrDefault(BookFormat.TXT)
}

@Entity(
    tableName = "chapters",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["bookId", "chapterIndex"], unique = true)]
)
data class ChapterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterIndex: Int,
    val title: String,
    val paragraphsJoined: String, // Separated by paragraph delimiter
    val sectionType: String = "CONTENT",
    val isSkipped: Boolean = false
) {
    fun paragraphs(): List<String> =
        paragraphsJoined.split(PARAGRAPH_DELIMITER).filter { it.isNotBlank() }

    companion object {
        const val PARAGRAPH_DELIMITER = "\u001E"
    }
}

@Entity(
    tableName = "chapter_audio_tracks",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["bookId", "chapterIndex"], unique = true)]
)
data class ChapterAudioTrackEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterIndex: Int,
    val voiceId: String,
    val audioFilePath: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val paragraphTimingsJson: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "prosody_segments",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["bookId", "chapterIndex", "paragraphIndex"], unique = true)]
)
data class ProsodySegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val emotion: String,
    val intensity: Float,
    val weightedPhrasesJson: String, // JSON array of strings
    val rateMultiplier: Float,
    val pitchOffset: Float,
    val pauseBeforeMs: Int,
    val pauseAfterMs: Int,
    val deliveryNote: String,
    val taggedScript: String,
    val cachedAudioPath: String? = null,
    val cachedVoiceId: String? = null,
    val source: String = "HEURISTIC", // "AI" or "HEURISTIC"
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "bookmarks",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["bookId"])]
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val bookTitle: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val paragraphIndex: Int,
    val snippet: String,
    val emotionTag: String = "Reflective",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

data class ReaderPreferences(
    val theme: ReadingTheme = ReadingTheme.PAPER,
    val fontSizeSp: Float = 18.5f,
    val lineHeightMultiplier: Float = 1.68f,
    val horizontalMarginDp: Float = 22f,
    val voiceMode: VoiceMode = VoiceMode.HYBRID_AI,
    val geminiVoice: GeminiVoicePersona = GeminiVoicePersona.KORE,
    val kokoroVoice: KokoroVoicePersona = KokoroVoicePersona.HEART,
    val offlineNeuralEngine: OfflineNeuralEngine = OfflineNeuralEngine.KOKORO,
    val pocketVoice: PocketVoicePersona = PocketVoicePersona.BRIA,
    val pocketSpeedProfile: PocketSpeedProfile = PocketSpeedProfile.AUTO,
    val kittenVoice: KittenVoicePersona = KittenVoicePersona.BELLA,
    val speedMultiplier: Float = 1.0f,
    val expressiveness: ExpressivenessLevel = ExpressivenessLevel.BALANCED,
    val prosodyLensEnabled: Boolean = true,
    val autoScrollEnabled: Boolean = true,
    val singlePassLiveProsody: Boolean = true,
    val allowAndroidTtsFallback: Boolean = false,
    val autoProcessWithKokoroOnImport: Boolean = true,
    val enabledTones: Set<String> = NarrationTone.defaultEnabledLabels
) {
    fun activeOfflineVoiceId(): String = when (offlineNeuralEngine) {
        OfflineNeuralEngine.KOKORO -> "kokoro_${kokoroVoice.name.lowercase()}"
        OfflineNeuralEngine.POCKET -> "pocket_${pocketVoice.name.lowercase()}"
        OfflineNeuralEngine.KITTEN -> "kitten_${kittenVoice.name.lowercase()}"
    }

    fun activeOfflineVoiceDisplayName(): String = when (offlineNeuralEngine) {
        OfflineNeuralEngine.KOKORO -> kokoroVoice.displayName
        OfflineNeuralEngine.POCKET -> pocketVoice.displayName
        OfflineNeuralEngine.KITTEN -> kittenVoice.displayName
    }
}
