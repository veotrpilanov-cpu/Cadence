package com.example

import com.example.ai.ChapterAudioChunker
import com.example.ai.ChapterProsodyPlanner
import com.example.ai.ChapterTrackStitcher
import com.example.ai.NarrationTone
import com.example.ai.PcmWavEncoder
import com.example.data.ProsodySegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChapterChunkingAndProsodyPlannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun chapterProsodyPlanner_batchesAndParsesWithToneSanitizationAndFallback() {
        val paragraphs = listOf(
            "Chapter One",
            "A sudden shadow lunged across the room! Stay back.",
            "The morning light settled gently over the harbor."
        )
        val batches = ChapterProsodyPlanner.batchParagraphs(paragraphs, maxChars = 65, maxParagraphs = 2)
        assertEquals(2, batches.size)
        assertEquals(listOf(0, 1), batches[0].items.map { it.index })
        assertEquals(listOf(2), batches[1].items.map { it.index })

        val withoutTense = NarrationTone.defaultEnabledLabels - NarrationTone.TENSE.label
        val prompt = ChapterProsodyPlanner.buildBatchPrompt("Chapter One", batches[0], null, withoutTense)
        assertFalse(prompt.contains("Tense"))
        assertTrue(prompt.contains("paragraphIndex"))

        val existingP0 = ProsodySegmentEntity(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 0,
            emotion = "Calm",
            intensity = 0.4f,
            weightedPhrasesJson = "[]",
            rateMultiplier = 0.95f,
            pitchOffset = 0.0f,
            pauseBeforeMs = 200,
            pauseAfterMs = 400,
            deliveryNote = "Old",
            taggedScript = "Chapter One",
            cachedAudioPath = "/tmp/p0.wav",
            cachedVoiceId = "Kore",
            source = "HEURISTIC"
        )

        // Paragraph 0 returned in JSON (with Tense disabled -> softened); paragraph 1 omitted -> heuristic fallback
        val rawJson = """
            ```json
            {
              "segments": [
                {
                  "paragraphIndex": 0,
                  "emotion": "Tense",
                  "intensity": 0.9,
                  "weightedPhrases": ["Chapter One"],
                  "rateMultiplier": 1.12,
                  "pitchOffset": 0.05,
                  "pauseBeforeMs": 120,
                  "pauseAfterMs": 300,
                  "deliveryNote": "Measured urgency",
                  "taggedScript": "[angry] [urgent] Chapter One"
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = ChapterProsodyPlanner.parseBatchResponse(
            bookId = 1L,
            chapterIndex = 0,
            batch = batches[0],
            rawOutput = rawJson,
            enabledTones = withoutTense,
            existingByIndex = mapOf(0 to existingP0)
        )

        assertEquals(2, parsed.size)
        val p0 = parsed[0]
        assertEquals("AI", p0.source)
        assertEquals(NarrationTone.REFLECTIVE.label, p0.emotion)
        assertEquals("/tmp/p0.wav", p0.cachedAudioPath)
        assertFalse(p0.taggedScript.contains("[angry]", ignoreCase = true))
        assertFalse(p0.taggedScript.contains("[urgent]", ignoreCase = true))

        val p1 = parsed[1]
        assertEquals("HEURISTIC", p1.source)
        assertTrue(p1.emotion in withoutTense)
    }

    @Test
    fun chapterAudioChunker_groupsParagraphsWeightsDominantToneAndSplitsHugeOnes() {
        val longWarm = "The warm glow of the hearth comforted everyone in the quiet cottage as snow drifted softly outside. ".repeat(6).trim()
        val hugeSingle = "Long narrative passage. ".repeat(140).trim()
        val paragraphs = listOf(
            "Part I",
            longWarm,
            "Another gentle sentence.",
            hugeSingle
        )
        val prosodyMap = mapOf(
            0 to ProsodySegmentEntity(
                bookId = 1L, chapterIndex = 0, paragraphIndex = 0,
                emotion = "Tense", intensity = 0.8f, weightedPhrasesJson = "[]",
                rateMultiplier = 1.04f, pitchOffset = 0.02f, pauseBeforeMs = 150, pauseAfterMs = 300,
                deliveryNote = "Suspense", taggedScript = "Part I", source = "AI"
            ),
            1 to ProsodySegmentEntity(
                bookId = 1L, chapterIndex = 0, paragraphIndex = 1,
                emotion = "Warm", intensity = 0.6f, weightedPhrasesJson = "[]",
                rateMultiplier = 0.96f, pitchOffset = 0.01f, pauseBeforeMs = 200, pauseAfterMs = 450,
                deliveryNote = "Warmly", taggedScript = "[warmly] $longWarm", source = "AI"
            )
        )

        val chunks = ChapterAudioChunker.buildChunks(
            bookId = 1L,
            chapterIndex = 0,
            paragraphs = paragraphs,
            prosodiesByParagraph = prosodyMap,
            enabledTones = NarrationTone.defaultEnabledLabels,
            targetMaxChars = 2_000,
            hardMaxChars = 2_600
        )

        assertEquals(2, chunks.size)
        // First chunk groups heading + warm prose + short trailing line, dominated by Warm (not 6-char Tense heading)
        assertEquals(listOf(0, 1, 2), chunks[0].paragraphIndices)
        assertEquals("Warm", chunks[0].dominantProsody.emotion)
        // Huge paragraph gets its own standalone chunk
        assertEquals(listOf(3), chunks[1].paragraphIndices)
    }

    @Test
    fun chapterTrackStitcher_stitchChunksPreservesSilenceAndProportionalParagraphTimings() {
        val sampleRate = 24000
        val bytesPerMs = (sampleRate * 2) / 1000
        val chunk0File = tempFolder.newFile("c0.wav").apply {
            writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(ByteArray(bytesPerMs * 2000), sampleRate))
        }
        val chunk1File = tempFolder.newFile("c1.wav").apply {
            writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(ByteArray(bytesPerMs * 1000), sampleRate))
        }
        val outFile = tempFolder.newFile("stitched_chunks.wav")

        val paragraphs = listOf(
            "Short.",
            "This is a substantially longer paragraph that takes most of the chunk duration to read aloud.",
            "Second chunk paragraph."
        )
        val chunks = ChapterAudioChunker.buildChunks(
            bookId = 1L,
            chapterIndex = 0,
            paragraphs = paragraphs,
            prosodiesByParagraph = emptyMap(),
            enabledTones = NarrationTone.defaultEnabledLabels,
            targetMaxChars = 110,
            hardMaxChars = 140
        )
        assertEquals(2, chunks.size)

        val stitched = ChapterTrackStitcher.stitchChunks(
            parts = listOf(
                ChapterTrackStitcher.ChunkWavPart(chunks[0], chunk0File, pauseAfterMs = 500),
                ChapterTrackStitcher.ChunkWavPart(chunks[1], chunk1File, pauseAfterMs = 400)
            ),
            outputFile = outFile
        )

        assertNotNull(stitched)
        stitched!!
        // 2000ms + 500ms silence + 1000ms = 3500ms
        assertEquals(3500L, stitched.totalDurationMs)
        assertEquals(3, stitched.timings.size)
        // Paragraph 0 starts at 0, paragraph 1 finishes at 2000ms and gets more time than "Short."
        assertEquals(0L, stitched.timings[0].startMs)
        assertEquals(2000L, stitched.timings[1].endMs)
        assertTrue((stitched.timings[1].endMs - stitched.timings[1].startMs) > (stitched.timings[0].endMs - stitched.timings[0].startMs))
        // Paragraph 2 starts right after the 500ms inter-chunk silence
        assertEquals(2500L, stitched.timings[2].startMs)
        assertEquals(3500L, stitched.timings[2].endMs)
    }
}
