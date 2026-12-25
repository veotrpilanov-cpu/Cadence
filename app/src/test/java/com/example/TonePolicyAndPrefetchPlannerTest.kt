package com.example

import com.example.ai.GeminiAiSupport
import com.example.ai.NarrationTone
import com.example.ai.TonePolicy
import com.example.data.ChapterEntity
import com.example.data.ExpressivenessLevel
import com.example.data.ProsodySegmentEntity
import com.example.narration.UpcomingParagraphPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TonePolicyAndPrefetchPlannerTest {

    @Test
    fun tonePolicy_toggleToneOffAndOnAndKeepsAtLeastOneEnabled() {
        val initial = NarrationTone.defaultEnabledLabels
        val withoutTense = TonePolicy.toggleTone(initial, NarrationTone.TENSE)
        assertFalse(NarrationTone.TENSE.label in withoutTense)
        assertEquals(initial.size - 1, withoutTense.size)

        val restored = TonePolicy.toggleTone(withoutTense, NarrationTone.TENSE)
        assertTrue(NarrationTone.TENSE.label in restored)
        assertEquals(initial.size, restored.size)

        // Cannot disable the last remaining enabled tone
        val onlyCalm = setOf(NarrationTone.CALM.label)
        val afterAttempt = TonePolicy.toggleTone(onlyCalm, NarrationTone.CALM)
        assertEquals(onlyCalm, afterAttempt)

        // Empty input normalizes back to all default tones
        assertEquals(NarrationTone.defaultEnabledLabels, TonePolicy.normalizeEnabled(emptySet()))
    }

    @Test
    fun tonePolicy_resolveAllowedEmotionFallsBackGentlyWhenDisabled() {
        val withoutTense = NarrationTone.defaultEnabledLabels - NarrationTone.TENSE.label
        assertEquals(
            NarrationTone.REFLECTIVE.label,
            TonePolicy.resolveAllowedEmotion("Tense", withoutTense)
        )

        val withoutTenseOrReflective = withoutTense - NarrationTone.REFLECTIVE.label
        assertEquals(
            NarrationTone.CALM.label,
            TonePolicy.resolveAllowedEmotion("Tense", withoutTenseOrReflective)
        )
    }

    @Test
    fun tonePolicy_sanitizeProsodyStripsHarshAndDisabledCuesAndSoftensDelivery() {
        val raw = ProsodySegmentEntity(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 0,
            emotion = "Tense",
            intensity = 0.92f,
            rateMultiplier = 1.12f,
            pitchOffset = 0.08f,
            pauseBeforeMs = 80,
            pauseAfterMs = 150,
            deliveryNote = "Measured urgency with crisp consonants",
            weightedPhrasesJson = "[]",
            taggedScript = "[angry] [urgent] Step back now! [sharp] Leave immediately.",
            source = "AI"
        )
        val withoutTense = NarrationTone.defaultEnabledLabels - NarrationTone.TENSE.label
        val sanitized = TonePolicy.sanitizeProsody(raw, withoutTense)

        assertEquals(NarrationTone.REFLECTIVE.label, sanitized.emotion)
        assertTrue(sanitized.intensity <= 0.62f)
        assertTrue(sanitized.rateMultiplier <= 1.0f)
        assertFalse(sanitized.taggedScript.contains("[angry]", ignoreCase = true))
        assertFalse(sanitized.taggedScript.contains("[urgent]", ignoreCase = true))
        assertFalse(sanitized.taggedScript.contains("[sharp]", ignoreCase = true))
        assertTrue(sanitized.taggedScript.contains("Step back now!"))
        assertFalse(sanitized.deliveryNote.contains("urg", ignoreCase = true))

        // Even when Tense is enabled, harsh cues are stripped and "urgent" notes are softened
        val withTense = TonePolicy.sanitizeProsody(raw, NarrationTone.defaultEnabledLabels)
        assertEquals(NarrationTone.TENSE.label, withTense.emotion)
        assertFalse(withTense.taggedScript.contains("[angry]", ignoreCase = true))
        assertTrue(withTense.taggedScript.contains("[urgent]", ignoreCase = true))
        assertEquals(TonePolicy.deliveryNoteForTone("Tense"), withTense.deliveryNote)
    }

    @Test
    fun buildTtsScript_omitsDisabledTenseAndSoftensEnabledTense() {
        val tenseProsody = ProsodySegmentEntity(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 0,
            emotion = "Tense",
            intensity = 0.85f,
            rateMultiplier = 1.05f,
            pitchOffset = 0.02f,
            pauseBeforeMs = 120,
            pauseAfterMs = 260,
            deliveryNote = "Measured urgency",
            weightedPhrasesJson = "[]",
            taggedScript = "[urgent] Watch the doorway carefully.",
            source = "AI"
        )

        val disabledScript = GeminiAiSupport.buildTtsScript(
            prosody = tenseProsody,
            rawText = "Watch the doorway carefully.",
            expressiveness = ExpressivenessLevel.DRAMATIC,
            enabledTones = NarrationTone.defaultEnabledLabels - NarrationTone.TENSE.label
        )
        assertFalse(disabledScript.contains("tense", ignoreCase = true))
        assertFalse(disabledScript.contains("urgent", ignoreCase = true))
        assertTrue(disabledScript.contains("reflective", ignoreCase = true))

        val enabledScript = GeminiAiSupport.buildTtsScript(
            prosody = tenseProsody,
            rawText = "Watch the doorway carefully.",
            expressiveness = ExpressivenessLevel.DRAMATIC,
            enabledTones = NarrationTone.defaultEnabledLabels
        )
        assertTrue(enabledScript.contains("measured, suspenseful", ignoreCase = true))
        assertTrue(enabledScript.contains("never harsh", ignoreCase = true))
    }

    @Test
    fun upcomingParagraphPlanner_continuesPastTwoWordParagraphUntilBufferMet() {
        val longParagraph = "The lantern glowed warmly across the quiet wooden table as rain traced long silver lines along the windowpane. ".repeat(10).trim()
        val chapters = listOf(
            ChapterEntity(
                id = 1L,
                bookId = 1L,
                chapterIndex = 0,
                title = "Chapter 1",
                paragraphsJoined = listOf(
                    "Full opening paragraph.",
                    "Two words",
                    "Third short line.",
                    longParagraph,
                    "Fifth paragraph."
                ).joinToString(ChapterEntity.PARAGRAPH_DELIMITER)
            ),
            ChapterEntity(
                id = 2L,
                bookId = 1L,
                chapterIndex = 1,
                title = "Table of Contents",
                paragraphsJoined = "Should be skipped entirely.",
                isSkipped = true
            ),
            ChapterEntity(
                id = 3L,
                bookId = 1L,
                chapterIndex = 2,
                title = "Chapter 2",
                paragraphsJoined = listOf(
                    longParagraph,
                    "Final paragraph after crossing chapters."
                ).joinToString(ChapterEntity.PARAGRAPH_DELIMITER)
            )
        )

        val queue = UpcomingParagraphPlanner.collectTargets(
            chapters = chapters,
            startChapterIndex = 0,
            startParagraphIndex = 1,
            minParagraphs = 5,
            maxParagraphs = 12,
            minChars = 1_800
        )

        assertTrue(queue.size >= 5)
        assertTrue(queue.sumOf { it.text.length } >= 1_800)
        // Starts at the two-word line, continues through the rest of chapter 0, skips chapter 1, enters chapter 2
        assertEquals(0, queue.first().chapterIndex)
        assertEquals(1, queue.first().paragraphIndex)
        assertEquals("Two words", queue.first().text)
        assertTrue(queue.none { it.chapterIndex == 1 })
        assertTrue(queue.any { it.chapterIndex == 2 })
    }

    @Test
    fun upcomingParagraphPlanner_respectsMaxParagraphCap() {
        val manyShorts = (0 until 25).joinToString(ChapterEntity.PARAGRAPH_DELIMITER) { "Short line $it" }
        val chapters = listOf(
            ChapterEntity(
                id = 1L,
                bookId = 1L,
                chapterIndex = 0,
                title = "Short Lines",
                paragraphsJoined = manyShorts
            )
        )
        val queue = UpcomingParagraphPlanner.collectTargets(
            chapters = chapters,
            startChapterIndex = 0,
            startParagraphIndex = 0,
            minParagraphs = 5,
            maxParagraphs = 12,
            minChars = 10_000
        )
        assertEquals(12, queue.size)
    }
}
