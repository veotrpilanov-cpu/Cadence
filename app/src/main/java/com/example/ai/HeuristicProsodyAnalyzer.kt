package com.example.ai

import com.example.data.ProsodySegmentEntity
import org.json.JSONArray

/**
 * Lightweight deterministic prosody estimator used only when offline or when cloud AI
 * prosody analysis is unavailable. Analyzes lexical cues, punctuation cadence, dialogue,
 * and sentence length to compute rate, pitch, pauses, and weighted key words.
 */
object HeuristicProsodyAnalyzer {

    private val tenseWords = setOf(
        "sudden", "suddenly", "danger", "blood", "scream", "shout", "ran", "running", "urgent",
        "dark", "shadow", "fear", "afraid", "terror", "crash", "sharp", "frozen", "panic",
        "storm", "knife", "escape", "breath", "heartbeat", "warning", "stop", "run", "never"
    )
    private val warmWords = setOf(
        "warm", "home", "heart", "love", "smile", "gentle", "tender", "kind", "embrace",
        "comfort", "hand", "hope", "golden", "sunlight", "morning", "dear", "friend", "safe"
    )
    private val joyfulWords = setOf(
        "laugh", "laughed", "joy", "bright", "wonderful", "delight", "happy", "dance",
        "celebrate", "sparkle", "gleam", "triumph", "victory", "cheer", "alive", "marvel"
    )
    private val melancholicWords = setOf(
        "alone", "lonely", "grief", "tears", "sorrow", "loss", "empty", "fade", "faded",
        "memory", "forgot", "forgotten", "rain", "grey", "gray", "quietly", "sigh", "goodbye",
        "miss", "missed", "heavy", "broken", "cold", "winter", "silent", "silence"
    )
    private val calmWords = setOf(
        "calm", "still", "peace", "peaceful", "breeze", "drift", "soft", "softly", "steady",
        "horizon", "garden", "water", "meadow", "rest", "breathe", "slow", "slowly", "evening"
    )
    private val stopWords = setOf(
        "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his",
        "from", "they", "will", "would", "there", "their", "what", "about", "which", "when",
        "into", "could", "other", "than", "then", "them", "these", "some", "been", "were",
        "very", "just", "over", "also", "back", "after", "only", "come", "made", "like"
    )

    fun analyze(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels
    ): ProsodySegmentEntity {
        val allowed = TonePolicy.normalizeEnabled(enabledTones)
        val lower = text.lowercase()
        val words = Regex("[a-z']+").findAll(lower).map { it.value }.toList()
        val scores = mutableMapOf(
            "Tense" to words.count { it in tenseWords },
            "Warm" to words.count { it in warmWords },
            "Joyful" to words.count { it in joyfulWords },
            "Melancholic" to words.count { it in melancholicWords },
            "Calm" to words.count { it in calmWords }
        )

        val exclamations = text.count { it == '!' }
        val questions = text.count { it == '?' }
        val ellipses = Regex("\\.{3}|…").findAll(text).count()
        val dashes = Regex("—|--").findAll(text).count()
        val hasDialogue = text.contains('"') || text.contains('“') || text.contains('”')

        val hadTenseCue = (scores["Tense"] ?: 0) > 0
        if (exclamations > 0) {
            val hadJoyfulOrWarm = (scores["Joyful"] ?: 0) > 0 || (scores["Warm"] ?: 0) > 0
            when {
                hadJoyfulOrWarm && !hadTenseCue -> scores["Joyful"] = (scores["Joyful"] ?: 0) + exclamations
                hadTenseCue && "Tense" in allowed -> scores["Tense"] = (scores["Tense"] ?: 0) + exclamations
                hadTenseCue -> {
                    // Tense was disabled: keep exclamation marks neutral so suspenseful text softens gently.
                }
                "Tense" in allowed -> scores["Tense"] = (scores["Tense"] ?: 0) + exclamations
                "Joyful" in allowed -> scores["Joyful"] = (scores["Joyful"] ?: 0) + exclamations
                else -> scores["Warm"] = (scores["Warm"] ?: 0) + exclamations
            }
        }

        val enabledScores = scores.filterKeys { it in allowed }
        val topEntry = enabledScores.maxByOrNull { it.value }
        val softenedFromDisabledTense = hadTenseCue && "Tense" !in allowed
        val rawEmotion = when {
            softenedFromDisabledTense -> "Tense"
            topEntry != null && topEntry.value > 0 -> topEntry.key
            else -> "Reflective"
        }
        val emotion = TonePolicy.resolveAllowedEmotion(rawEmotion, allowed)
        val maxIntensity = when {
            softenedFromDisabledTense -> 0.62f
            emotion == "Tense" -> 0.78f
            else -> 0.90f
        }
        val rawIntensity = when {
            softenedFromDisabledTense -> 0.56f
            topEntry == null || topEntry.value == 0 -> 0.42f + (exclamations * 0.10f)
            else -> 0.48f + (topEntry.value * 0.10f) + (exclamations * 0.08f)
        }.coerceIn(0.35f, maxIntensity)

        val (rate, pitch, pauseBefore, pauseAfter, note) = when (emotion) {
            "Tense" -> ProsodyTuple(1.02f, 0.01f, 200, 440, TonePolicy.deliveryNoteForTone("Tense"))
            "Joyful" -> ProsodyTuple(1.04f, 0.06f, 160, 390, TonePolicy.deliveryNoteForTone("Joyful"))
            "Warm" -> ProsodyTuple(0.96f, 0.01f, 220, 460, TonePolicy.deliveryNoteForTone("Warm"))
            "Melancholic" -> ProsodyTuple(0.91f, -0.05f, 300, 560, TonePolicy.deliveryNoteForTone("Melancholic"))
            "Calm" -> ProsodyTuple(0.92f, -0.02f, 260, 520, TonePolicy.deliveryNoteForTone("Calm"))
            else -> ProsodyTuple(0.97f, 0.0f, 220, 460, TonePolicy.deliveryNoteForTone("Reflective"))
        }

        val adjustedPauseAfter = (pauseAfter + ellipses * 180 + dashes * 100 + questions * 90)
            .coerceIn(240, 1100)
        val weighted = extractWeightedWords(text, emotion)
        val tagPrefix = when (emotion) {
            "Tense" -> "[softly suspenseful]"
            "Joyful" -> "[warmly lifted]"
            "Warm" -> "[warmly]"
            "Melancholic" -> "[softly, thoughtfully]"
            "Calm" -> "[calmly]"
            else -> "[thoughtfully]"
        }
        val dialogueHint = if (hasDialogue) " [natural dialogue]" else ""

        return ProsodySegmentEntity(
            bookId = bookId,
            chapterIndex = chapterIndex,
            paragraphIndex = paragraphIndex,
            emotion = emotion,
            intensity = rawIntensity,
            weightedPhrasesJson = JSONArray(weighted).toString(),
            rateMultiplier = rate,
            pitchOffset = pitch,
            pauseBeforeMs = pauseBefore,
            pauseAfterMs = adjustedPauseAfter,
            deliveryNote = note,
            taggedScript = "$tagPrefix$dialogueHint $text",
            source = "HEURISTIC"
        )
    }

    private fun extractWeightedWords(text: String, emotion: String): List<String> {
        val emotionLexicon = when (emotion) {
            "Tense" -> tenseWords
            "Warm" -> warmWords
            "Joyful" -> joyfulWords
            "Melancholic" -> melancholicWords
            "Calm" -> calmWords
            else -> emptySet()
        }
        val candidates = Regex("[A-Za-z][A-Za-z'’-]{3,}").findAll(text)
            .map { it.value }
            .distinctBy { it.lowercase() }
            .filter { it.lowercase() !in stopWords }
            .sortedByDescending { word ->
                val lower = word.lowercase()
                (if (lower in emotionLexicon) 20 else 0) + word.length.coerceAtMost(12)
            }
            .take(4)
            .toList()
        return candidates
    }

    private data class ProsodyTuple(
        val rate: Float,
        val pitch: Float,
        val pauseBefore: Int,
        val pauseAfter: Int,
        val note: String
    )
}
