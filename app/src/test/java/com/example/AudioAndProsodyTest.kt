package com.example

import com.example.ai.ChapterTrackStitcher
import com.example.ai.HeuristicProsodyAnalyzer
import com.example.ai.PcmWavEncoder
import com.example.ai.StitchedChapterTrack
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioAndProsodyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pcmWavEncoder_wrapsRawPcmWithValidRiffHeaderAndParsedSampleRate() {
        val pcm = ByteArray(4800) { (it % 127).toByte() } // 0.1s at 24kHz 16-bit mono
        val wav = PcmWavEncoder.ensurePlayableAudio(pcm, "audio/L16;codec=pcm;rate=16000")

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM format
        assertEquals(1.toShort(), buf.getShort(22)) // mono
        assertEquals(16000, buf.getInt(24)) // parsed sample rate
        assertEquals(16.toShort(), buf.getShort(34)) // 16-bit
        assertEquals(pcm.size, buf.getInt(40))
    }

    @Test
    fun pcmWavEncoder_fallsBackTo24kHzForInvalidRateAndPassesThroughContainers() {
        val pcm = ByteArray(100)
        val defaultWav = PcmWavEncoder.ensurePlayableAudio(pcm, "audio/L16;rate=999999")
        val buf = ByteBuffer.wrap(defaultWav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24000, buf.getInt(24))

        val alreadyWav = PcmWavEncoder.wrapPcm16MonoAsWav(pcm, 24000)
        assertArrayEquals(alreadyWav, PcmWavEncoder.ensurePlayableAudio(alreadyWav, "audio/wav"))

        val mp3Bytes = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0)
        assertArrayEquals(mp3Bytes, PcmWavEncoder.ensurePlayableAudio(mp3Bytes, "audio/mpeg"))

        val oggBytes = "OggS\u0000\u0002".toByteArray(Charsets.US_ASCII)
        assertArrayEquals(oggBytes, PcmWavEncoder.ensurePlayableAudio(oggBytes, "audio/ogg"))
    }

    @Test
    fun chapterTrackStitcher_concatenatesPartsWithExactSilenceAndTimings() {
        val sampleRate = 24000
        val bytesPerMs = (sampleRate * 2) / 1000 // 48 bytes per ms
        val part0File = tempFolder.newFile("p0.wav").apply {
            writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(ByteArray(bytesPerMs * 1000), sampleRate)) // 1000ms
        }
        val part1File = tempFolder.newFile("p1.wav").apply {
            writeBytes(PcmWavEncoder.wrapPcm16MonoAsWav(ByteArray(bytesPerMs * 500), sampleRate)) // 500ms
        }
        val missingFile = File(tempFolder.root, "missing.wav")
        val outputFile = File(tempFolder.root, "chapter_track.wav")

        val stitched = ChapterTrackStitcher.stitch(
            parts = listOf(
                ChapterTrackStitcher.WavPart(paragraphIndex = 0, file = part0File, pauseAfterMs = 400),
                ChapterTrackStitcher.WavPart(paragraphIndex = 1, file = missingFile, pauseAfterMs = 300),
                ChapterTrackStitcher.WavPart(paragraphIndex = 2, file = part1File, pauseAfterMs = 500)
            ),
            outputFile = outputFile
        )

        assertNotNull(stitched)
        stitched!!
        assertTrue(outputFile.exists())
        // 1000ms + 400ms silence + 500ms = 1900ms (no trailing silence after last segment)
        assertEquals(1900L, stitched.totalDurationMs)
        assertEquals(2, stitched.timings.size)
        assertEquals(0, stitched.timings[0].paragraphIndex)
        assertEquals(0L, stitched.timings[0].startMs)
        assertEquals(1000L, stitched.timings[0].endMs)
        assertEquals(2, stitched.timings[1].paragraphIndex)
        assertEquals(1400L, stitched.timings[1].startMs)
        assertEquals(1900L, stitched.timings[1].endMs)

        // Round-trip JSON timings serialization
        val parsedTimings = StitchedChapterTrack.parseTimings(stitched.timingsToJson())
        assertEquals(stitched.timings, parsedTimings)
    }

    @Test
    fun chapterTrackStitcher_returnsNullForEmptyInput() {
        val out = File(tempFolder.root, "empty.wav")
        assertNull(ChapterTrackStitcher.stitch(emptyList(), out))
    }

    @Test
    fun heuristicProsodyAnalyzer_detectsJoyfulExclamationAndEmotionsAccurately() {
        val joyful = HeuristicProsodyAnalyzer.analyze(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 0,
            text = "What a wonderful, bright morning! We laughed with delight!"
        )
        assertEquals("Joyful", joyful.emotion)
        assertEquals("HEURISTIC", joyful.source)
        assertTrue(joyful.intensity in 0.35f..0.95f)

        val tense = HeuristicProsodyAnalyzer.analyze(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 1,
            text = "A sudden shadow lunged through the storm! Escape was impossible."
        )
        assertEquals("Tense", tense.emotion)

        val melancholic = HeuristicProsodyAnalyzer.analyze(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 2,
            text = "Rain tapped softly on the cold glass… she whispered goodbye alone."
        )
        assertEquals("Melancholic", melancholic.emotion)
        assertTrue(melancholic.pauseAfterMs >= 700) // lengthened by ellipsis

        val reflective = HeuristicProsodyAnalyzer.analyze(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 3,
            text = "The clock on the wooden mantel kept its steady rhythm."
        )
        assertTrue(reflective.emotion == "Reflective" || reflective.emotion == "Calm")
        assertTrue(reflective.rateMultiplier in 0.85f..1.15f)
        assertTrue(reflective.pitchOffset in -0.10f..0.10f)
    }

    @Test
    fun heuristicProsodyAnalyzer_avoidsTenseWhenDisabled() {
        val withoutTense = com.example.ai.NarrationTone.defaultEnabledLabels - "Tense"
        val softened = HeuristicProsodyAnalyzer.analyze(
            bookId = 1L,
            chapterIndex = 0,
            paragraphIndex = 1,
            text = "A sudden shadow lunged through the storm! Escape was impossible.",
            enabledTones = withoutTense
        )
        assertTrue(softened.emotion != "Tense")
        assertTrue(softened.emotion in withoutTense)
        assertTrue(softened.intensity <= 0.62f)
    }

    @Test
    fun chapterAudioEncoder_parsesValidWavLayoutAndRejectsInvalidHeaders() {
        val pcm = ByteArray(4800)
        val wav = PcmWavEncoder.wrapPcm16MonoAsWav(pcm, 24000)
        val layout = com.example.ai.ChapterAudioEncoder.parseWavLayout(wav, wav.size)
        assertNotNull(layout)
        layout!!
        assertEquals(24000, layout.sampleRate)
        assertEquals(1, layout.channels)
        assertEquals(16, layout.bitsPerSample)
        assertEquals(44, layout.dataOffset)
        assertEquals(4800, layout.dataSize)

        assertNull(com.example.ai.ChapterAudioEncoder.parseWavLayout(ByteArray(16)))
        assertNull(com.example.ai.ChapterAudioEncoder.parseWavLayout("NOT_A_WAV".repeat(10).toByteArray()))
    }
}
