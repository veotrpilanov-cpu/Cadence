package com.example

import com.example.ai.ChapterTrackStitcher
import com.example.ai.KokoroPcmProcessor
import com.example.ai.KokoroTtsEngine
import com.example.ai.PcmWavEncoder
import com.example.data.ChapterEntity
import com.example.data.KokoroVoicePersona
import com.example.data.ReaderPreferences
import com.example.narration.BookProcessingState
import com.example.narration.KokoroBookProcessor
import com.example.narration.KokoroChapterWindowPlanner
import com.example.narration.ProcessingEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

class KokoroBookProcessingTest {

    @Test
    fun kokoroVoiceId_formatsConsistentlyForStoredTracks() {
        assertEquals("kokoro_heart", KokoroBookProcessor.voiceIdFor(KokoroVoicePersona.HEART))
        assertEquals("kokoro_george", KokoroBookProcessor.voiceIdFor(KokoroVoicePersona.GEORGE))
        assertEquals("kokoro_fable", KokoroBookProcessor.voiceIdFor(KokoroVoicePersona.FABLE))
    }

    @Test
    fun kokoroVoicePersona_tagsUsAndUkAccentsForLexiconSelection() {
        assertFalse(KokoroVoicePersona.HEART.isBritish)
        assertFalse(KokoroVoicePersona.BELLA.isBritish)
        assertFalse(KokoroVoicePersona.MICHAEL.isBritish)
        assertTrue(KokoroVoicePersona.EMMA.isBritish)
        assertTrue(KokoroVoicePersona.FABLE.isBritish)
        assertTrue(KokoroVoicePersona.GEORGE.isBritish)
    }

    @Test
    fun kokoroOptimalThreads_avoidsSpillingOntoLittleCores() {
        assertEquals(2, KokoroTtsEngine.computeOptimalThreads(2))
        assertEquals(2, KokoroTtsEngine.computeOptimalThreads(3))
        assertEquals(3, KokoroTtsEngine.computeOptimalThreads(4))
        assertEquals(4, KokoroTtsEngine.computeOptimalThreads(6))
        assertEquals(4, KokoroTtsEngine.computeOptimalThreads(8))
        assertEquals(4, KokoroTtsEngine.computeOptimalThreads(12))
    }

    @Test
    fun rollingWindowPlanner_selectsCurrentPlusNextThreePlayableChapters() {
        assertEquals(3, KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD)
        val chapters = (0..7).map { idx ->
            ChapterEntity(
                id = idx.toLong() + 1L,
                bookId = 1L,
                chapterIndex = idx,
                title = "Chapter $idx",
                paragraphsJoined = "Line",
                isSkipped = idx == 0 || idx == 3 // skip cover/ToC and an interlude
            )
        }

        val window = KokoroChapterWindowPlanner.selectTargetChapters(
            allChapters = chapters,
            startChapterIndex = 2
        )
        assertEquals(listOf(2, 4, 5, 6), window.map { it.chapterIndex })

        val single = KokoroChapterWindowPlanner.selectTargetChapters(
            allChapters = chapters,
            startChapterIndex = 2,
            onlyChapterIndex = 3
        )
        assertEquals(listOf(3), single.map { it.chapterIndex })

        val allRemaining = KokoroChapterWindowPlanner.selectTargetChapters(
            allChapters = chapters,
            startChapterIndex = 4,
            maxChaptersAhead = null
        )
        assertEquals(listOf(4, 5, 6, 7), allRemaining.map { it.chapterIndex })
    }

    @Test
    fun singlePassPcmEncoder_matchesMultiPassTrimFadeAndConvert() {
        val sampleRate = 24000
        val samples = FloatArray(6000) { idx ->
            when {
                idx < 1200 || idx > 4800 -> 0.0005f // leading & trailing silence
                else -> kotlin.math.sin(idx * 0.08).toFloat() * 0.7f
            }
        }
        val expected = KokoroTtsEngine.floatSamplesToPcm16(
            KokoroPcmProcessor.processForSeamlessPlayback(
                samples = samples,
                sampleRate = sampleRate,
                leadPadMs = 20,
                tailPadMs = 40
            )
        )
        val actual = KokoroPcmProcessor.processAndEncodePcm16(
            samples = samples,
            sampleRate = sampleRate,
            leadPadMs = 20,
            tailPadMs = 40
        )
        assertArrayEquals(expected, actual)
    }

    @Test
    fun processingEngine_defaultsSafelyForLegacyWorkData() {
        assertEquals(ProcessingEngine.GEMINI_AI, ProcessingEngine.fromName(null))
        assertEquals(ProcessingEngine.GEMINI_AI, ProcessingEngine.fromName("UNKNOWN"))
        assertEquals(ProcessingEngine.KOKORO_OFFLINE, ProcessingEngine.fromName("KOKORO_OFFLINE"))
        assertEquals(ProcessingEngine.GEMINI_AI, ProcessingEngine.fromName("GEMINI_AI"))
    }

    @Test
    fun autoProcessWithKokoroOnImport_defaultsEnabled() {
        assertTrue(ReaderPreferences().autoProcessWithKokoroOnImport)
    }

    @Test
    fun bookProcessingState_computesClampedProgressFraction() {
        val empty = BookProcessingState(bookId = 1L, completedParagraphs = 5, totalParagraphs = 0)
        assertEquals(0f, empty.progressFraction, 0.0001f)

        val partial = BookProcessingState(
            bookId = 1L,
            engine = ProcessingEngine.KOKORO_OFFLINE,
            completedParagraphs = 12,
            totalParagraphs = 48
        )
        assertEquals(0.25f, partial.progressFraction, 0.0001f)
        assertEquals(ProcessingEngine.KOKORO_OFFLINE, partial.engine)
    }

    @Test
    fun chapterTrackStitcher_streamsValidWavHeaderAndExactTimings() {
        val tempDir = createTempDirectory("cadence_stitch_test").toFile()
        try {
            val sampleRate = 24000
            val bytesPerMs = (sampleRate * 2) / 1000 // 48 bytes per ms
            val p0Pcm = ByteArray(bytesPerMs * 1000) { (it % 127).toByte() } // 1000 ms
            val p1Pcm = ByteArray(bytesPerMs * 500) { ((it * 3) % 127).toByte() } // 500 ms

            val p0File = File(tempDir, "p_0.wav").apply {
                writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(p0Pcm, sampleRate))
            }
            val p1File = File(tempDir, "p_1.wav").apply {
                writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(p1Pcm, sampleRate))
            }
            val outFile = File(tempDir, "chapter_0.wav")

            val stitched = ChapterTrackStitcher.stitch(
                parts = listOf(
                    ChapterTrackStitcher.WavPart(paragraphIndex = 0, file = p0File, pauseAfterMs = 250),
                    ChapterTrackStitcher.WavPart(paragraphIndex = 1, file = p1File, pauseAfterMs = 300)
                ),
                outputFile = outFile
            )

            assertNotNull(stitched)
            stitched!!
            assertFalse(File(tempDir, "chapter_0.wav.stitchtmp").exists())
            assertTrue(outFile.exists())

            val expectedPcmBytes = p0Pcm.size + (250 * bytesPerMs) + p1Pcm.size
            assertEquals(expectedPcmBytes.toLong() + 44L, outFile.length())
            assertEquals(1750L, stitched.totalDurationMs)

            assertEquals(2, stitched.timings.size)
            assertEquals(0L, stitched.timings[0].startMs)
            assertEquals(1000L, stitched.timings[0].endMs)
            assertEquals(1250L, stitched.timings[1].startMs)
            assertEquals(1750L, stitched.timings[1].endMs)

            val headerBytes = outFile.inputStream().use { input ->
                ByteArray(44).also { input.read(it) }
            }
            assertEquals("RIFF", String(headerBytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(headerBytes, 8, 4, Charsets.US_ASCII))
            val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(expectedPcmBytes + 36, buf.getInt(4))
            assertEquals(sampleRate, buf.getInt(24))
            assertEquals(expectedPcmBytes, buf.getInt(40))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun chapterTrackStitcher_readPcm16FromWavFile_roundTripsExactBytes() {
        val tempDir = createTempDirectory("cadence_wav_read_test").toFile()
        try {
            val sampleRate = 24000
            val pcm = ByteArray(9600) { ((it * 7) % 120).toByte() }
            val wavFile = File(tempDir, "p_0.wav").apply {
                writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(pcm, sampleRate))
            }

            val parsed = ChapterTrackStitcher.readPcm16FromWavFile(wavFile)
            assertNotNull(parsed)
            assertEquals(sampleRate, parsed!!.second)
            assertArrayEquals(pcm, parsed.first)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
