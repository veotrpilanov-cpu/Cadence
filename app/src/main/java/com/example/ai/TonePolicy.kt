package com.example.ai

import com.example.data.ProsodySegmentEntity

enum class NarrationTone(val label: String, val description: String) {
    CALM("Calm", "Even, tranquil cadence"),
    WARM("Warm", "Gentle warmth and empathy"),
    TENSE("Tense", "Measured suspense (turn off for gentler reading)"),
    JOYFUL("Joyful", "Bright, lively energy"),
    MELANCHOLIC("Melancholic", "Soft, lingering reflection"),
    REFLECTIVE("Reflective", "Balanced literary delivery");

    companion object {
        val defaultEnabledLabels: Set<String> = entries.map { it.label }.toSet()

        fun fromLabel(label: String?): NarrationTone? =
            entries.firstOrNull { it.label.equals(label?.trim(), ignoreCase = true) }
    }
}

/**
 * Pure Kotlin policy for enabling/disabling emotional narration tones and keeping TTS cues
 * pleasant and literary (never harsh or aggressively confrontational).
 */
object TonePolicy {

    private val harshCueRegex = Regex(
        "\\[(?:angry|angrily|attacking|aggressive|aggressively|hostile|furious|fury|harsh|harshly|snarling|shouting|yelling|screaming|biting|venomous|accusing|confrontational)[^\\]]*\\]",
        RegexOption.IGNORE_CASE
    )

    private val toneCueRegexes: Map<NarrationTone, Regex> = mapOf(
        NarrationTone.TENSE to Regex(
            "\\[(?:tense|urgent|urgently|sharp|sharply|alarmed|panic|panicked|frantic|ominous|menacing|fierce|stern|sternly|cold|coldly|abrupt)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        ),
        NarrationTone.MELANCHOLIC to Regex(
            "\\[(?:somber|sad|sadly|melancholic|grief|mournful|tearful|weary|heavy|sorrowful)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        ),
        NarrationTone.JOYFUL to Regex(
            "\\[(?:excited|excitedly|joyful|joyfully|cheerful|cheery|giddy|elated|triumphant|exuberant)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        ),
        NarrationTone.WARM to Regex(
            "\\[(?:warm|warmly|tender|tenderly|affectionate|loving|fondly)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        ),
        NarrationTone.CALM to Regex(
            "\\[(?:calm|calmly|serene|tranquil|soothing|peaceful)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        ),
        NarrationTone.REFLECTIVE to Regex(
            "\\[(?:thoughtful|thoughtfully|reflective|pensive|wistful|measured)[^\\]]*\\]",
            RegexOption.IGNORE_CASE
        )
    )

    private val fallbackOrder: Map<NarrationTone, List<NarrationTone>> = mapOf(
        NarrationTone.TENSE to listOf(
            NarrationTone.REFLECTIVE, NarrationTone.CALM, NarrationTone.WARM,
            NarrationTone.MELANCHOLIC, NarrationTone.JOYFUL
        ),
        NarrationTone.MELANCHOLIC to listOf(
            NarrationTone.REFLECTIVE, NarrationTone.CALM, NarrationTone.WARM,
            NarrationTone.JOYFUL, NarrationTone.TENSE
        ),
        NarrationTone.JOYFUL to listOf(
            NarrationTone.WARM, NarrationTone.REFLECTIVE, NarrationTone.CALM,
            NarrationTone.MELANCHOLIC, NarrationTone.TENSE
        ),
        NarrationTone.WARM to listOf(
            NarrationTone.CALM, NarrationTone.REFLECTIVE, NarrationTone.JOYFUL,
            NarrationTone.MELANCHOLIC, NarrationTone.TENSE
        ),
        NarrationTone.CALM to listOf(
            NarrationTone.REFLECTIVE, NarrationTone.WARM, NarrationTone.MELANCHOLIC,
            NarrationTone.JOYFUL, NarrationTone.TENSE
        ),
        NarrationTone.REFLECTIVE to listOf(
            NarrationTone.CALM, NarrationTone.WARM, NarrationTone.MELANCHOLIC,
            NarrationTone.JOYFUL, NarrationTone.TENSE
        )
    )

    fun normalizeEnabled(enabledTones: Set<String>): Set<String> {
        val valid = enabledTones.mapNotNull { NarrationTone.fromLabel(it)?.label }.toSet()
        return valid.ifEmpty { NarrationTone.defaultEnabledLabels }
    }

    fun isToneEnabled(emotion: String?, enabledTones: Set<String>): Boolean {
        val allowed = normalizeEnabled(enabledTones)
        val parsed = NarrationTone.fromLabel(emotion) ?: return true
        return parsed.label in allowed
    }

    fun toggleTone(currentEnabled: Set<String>, tone: NarrationTone): Set<String> {
        val normalized = normalizeEnabled(currentEnabled).toMutableSet()
        if (tone.label in normalized) {
            // Always keep at least one tone active so narration always has a valid delivery style.
            if (normalized.size > 1) {
                normalized.remove(tone.label)
            }
        } else {
            normalized.add(tone.label)
        }
        return normalized
    }

    fun resolveAllowedEmotion(rawEmotion: String?, enabledTones: Set<String>): String {
        val allowed = normalizeEnabled(enabledTones)
        val parsed = NarrationTone.fromLabel(rawEmotion) ?: NarrationTone.REFLECTIVE
        if (parsed.label in allowed) return parsed.label

        val candidate = fallbackOrder[parsed]?.firstOrNull { it.label in allowed }
            ?: NarrationTone.entries.firstOrNull { it.label in allowed }
            ?: NarrationTone.REFLECTIVE
        return candidate.label
    }

    fun deliveryNoteForTone(emotion: String): String = when (NarrationTone.fromLabel(emotion)) {
        NarrationTone.TENSE -> "Poised, subtle suspense without harshness"
        NarrationTone.JOYFUL -> "Warm, lifted cadence with easy brightness"
        NarrationTone.WARM -> "Gentle warmth and unhurried breath"
        NarrationTone.MELANCHOLIC -> "Soft, reflective register with gentle pauses"
        NarrationTone.CALM -> "Even, tranquil literary cadence"
        else -> "Balanced, composed literary narration"
    }

    fun stripDisallowedCues(script: String, enabledTones: Set<String>): String {
        val allowed = normalizeEnabled(enabledTones)
        var cleaned = harshCueRegex.replace(script, "")
        for ((tone, regex) in toneCueRegexes) {
            if (tone.label !in allowed) {
                cleaned = regex.replace(cleaned, "")
            }
        }
        return cleaned.replace(Regex("\\s{2,}"), " ").trim()
    }

    fun sanitizeProsody(
        prosody: ProsodySegmentEntity,
        enabledTones: Set<String>
    ): ProsodySegmentEntity {
        val allowed = normalizeEnabled(enabledTones)
        val wasAllowed = isToneEnabled(prosody.emotion, allowed)
        val safeEmotion = resolveAllowedEmotion(prosody.emotion, allowed)
        val safeScript = stripDisallowedCues(prosody.taggedScript, allowed)

        if (wasAllowed) {
            return prosody.copy(
                emotion = safeEmotion,
                taggedScript = safeScript,
                deliveryNote = if (safeEmotion == NarrationTone.TENSE.label &&
                    prosody.deliveryNote.contains("urg", ignoreCase = true)
                ) {
                    deliveryNoteForTone(safeEmotion)
                } else {
                    prosody.deliveryNote
                }
            )
        }

        // Tone was disabled by the user — soften rate, pitch, intensity, and note into calm bounds.
        val (rate, pitch, pauseBefore, pauseAfter) = when (NarrationTone.fromLabel(safeEmotion)) {
            NarrationTone.CALM -> listOf(0.94f, -0.02f, 240, 500)
            NarrationTone.WARM -> listOf(0.97f, 0.01f, 220, 460)
            NarrationTone.MELANCHOLIC -> listOf(0.92f, -0.04f, 280, 540)
            NarrationTone.JOYFUL -> listOf(1.02f, 0.04f, 180, 400)
            else -> listOf(0.97f, 0.0f, 220, 460)
        }
        return prosody.copy(
            emotion = safeEmotion,
            intensity = prosody.intensity.coerceAtMost(0.62f),
            rateMultiplier = rate as Float,
            pitchOffset = pitch as Float,
            pauseBeforeMs = pauseBefore as Int,
            pauseAfterMs = pauseAfter as Int,
            deliveryNote = deliveryNoteForTone(safeEmotion),
            taggedScript = safeScript
        )
    }
}
