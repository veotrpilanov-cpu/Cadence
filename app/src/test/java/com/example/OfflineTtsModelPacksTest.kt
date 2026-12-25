package com.example

import com.example.ai.KittenModelSpec
import com.example.ai.KokoroTtsEngine
import com.example.ai.PocketModelSpec
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.ReaderPreferences
import com.example.narration.KokoroBookProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class OfflineTtsModelPacksTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pocketModelSpec_filtersEntriesAndBlocksTraversal() {
        assertTrue(PocketModelSpec.shouldExtractEntry("lm_flow.int8.onnx"))
        assertTrue(PocketModelSpec.shouldExtractEntry("lm_main.int8.onnx"))
        assertTrue(PocketModelSpec.shouldExtractEntry("encoder.onnx"))
        assertTrue(PocketModelSpec.shouldExtractEntry("decoder.int8.onnx"))
        assertTrue(PocketModelSpec.shouldExtractEntry("text_conditioner.onnx"))
        assertTrue(PocketModelSpec.shouldExtractEntry("vocab.json"))
        assertTrue(PocketModelSpec.shouldExtractEntry("token_scores.json"))
        assertTrue(PocketModelSpec.shouldExtractEntry("test_wavs/bria.wav"))
        assertTrue(PocketModelSpec.shouldExtractEntry("test_wavs/frenchAccent.wav"))

        assertFalse(PocketModelSpec.shouldExtractEntry("test_wavs/notes.txt"))
        assertFalse(PocketModelSpec.shouldExtractEntry("../evil.onnx"))
        assertFalse(PocketModelSpec.shouldExtractEntry("test_wavs/../../escape.wav"))
        assertFalse(PocketModelSpec.shouldExtractEntry("README.md"))
        assertFalse(PocketModelSpec.shouldExtractEntry(""))
    }

    @Test
    fun pocketModelSpec_validatesBundleAndResolvesReferenceClip() {
        val dir = tempFolder.newFolder("pocket")
        assertNotNull(PocketModelSpec.validateModelDirectory(dir))

        RandomAccessFile(File(dir, "lm_flow.int8.onnx"), "rw").use { it.setLength(200_000L) }
        RandomAccessFile(File(dir, "lm_main.int8.onnx"), "rw").use { it.setLength(1_500_000L) }
        RandomAccessFile(File(dir, "encoder.onnx"), "rw").use { it.setLength(600_000L) }
        RandomAccessFile(File(dir, "decoder.int8.onnx"), "rw").use { it.setLength(600_000L) }
        RandomAccessFile(File(dir, "text_conditioner.onnx"), "rw").use { it.setLength(200_000L) }
        File(dir, "vocab.json").writeBytes(ByteArray(256))
        File(dir, "token_scores.json").writeBytes(ByteArray(256))

        // Still fails until at least one valid bundled reference WAV exists
        assertFalse(PocketModelSpec.isModelDirectoryReady(dir))

        val wavDir = File(dir, "test_wavs").apply { mkdirs() }
        val bria = File(wavDir, "bria.wav").apply { writeBytes(ByteArray(4_096)) }
        assertNull(PocketModelSpec.validateModelDirectory(dir))
        assertTrue(PocketModelSpec.isModelDirectoryReady(dir))

        // Falls back cleanly to bria.wav when frenchAccent.wav is absent
        assertEquals(bria.canonicalPath, PocketModelSpec.resolveReferenceWav(dir, PocketVoicePersona.FRENCH_ACCENT)?.canonicalPath)

        val claire = File(wavDir, "frenchAccent.wav").apply { writeBytes(ByteArray(4_096)) }
        assertEquals(claire.canonicalPath, PocketModelSpec.resolveReferenceWav(dir, PocketVoicePersona.FRENCH_ACCENT)?.canonicalPath)
    }

    @Test
    fun kittenModelSpec_filtersEntriesAndValidatesSmallVoicesBin() {
        assertTrue(KittenModelSpec.shouldExtractEntry("model.fp16.onnx"))
        assertTrue(KittenModelSpec.shouldExtractEntry("voices.bin"))
        assertTrue(KittenModelSpec.shouldExtractEntry("tokens.txt"))
        assertTrue(KittenModelSpec.shouldExtractEntry("espeak-ng-data/en_dict"))

        assertFalse(KittenModelSpec.shouldExtractEntry("../escape.bin"))
        assertFalse(KittenModelSpec.shouldExtractEntry("espeak-ng-data/../../evil"))
        assertFalse(KittenModelSpec.shouldExtractEntry("LICENSE"))

        val dir = tempFolder.newFolder("kitten")
        assertFalse(KittenModelSpec.isModelDirectoryReady(dir))

        RandomAccessFile(File(dir, "model.fp16.onnx"), "rw").use { it.setLength(6_000_000L) }
        File(dir, "voices.bin").writeBytes(ByteArray(8_192)) // real Kitten v0.1 voices.bin is ~8.2 KB
        File(dir, "tokens.txt").writeBytes(ByteArray(1_060))

        // Base archive files are valid for fast in-place lexicon upgrade, but pack is not ready until lexicon-en-us.txt exists.
        assertTrue(KittenModelSpec.hasBaseFilesReady(dir))
        assertFalse(KittenModelSpec.isModelDirectoryReady(dir))
        assertTrue(KittenModelSpec.validateModelDirectory(dir)?.contains(KittenModelSpec.LEXICON_FILE_NAME) == true)

        RandomAccessFile(File(dir, KittenModelSpec.LEXICON_FILE_NAME), "rw").use {
            it.setLength(KittenModelSpec.LEXICON_MIN_BYTES + 1_024L)
        }
        assertNull(KittenModelSpec.validateModelDirectory(dir))
        assertTrue(KittenModelSpec.isModelDirectoryReady(dir))
    }

    @Test
    fun kittenVoicePersona_hasVerifiedSpeakerIdsZeroThroughSeven() {
        assertEquals(0, KittenVoicePersona.JASPER.speakerId)
        assertEquals(1, KittenVoicePersona.BELLA.speakerId)
        assertEquals(2, KittenVoicePersona.BRUNO.speakerId)
        assertEquals(3, KittenVoicePersona.LUNA.speakerId)
        assertEquals(4, KittenVoicePersona.HUGO.speakerId)
        assertEquals(5, KittenVoicePersona.ROSIE.speakerId)
        assertEquals(6, KittenVoicePersona.LEO.speakerId)
        assertEquals(7, KittenVoicePersona.KIKI.speakerId)
        assertEquals((0..7).toSet(), KittenVoicePersona.entries.map { it.speakerId }.toSet())
    }

    @Test
    fun offlineEngineVoiceIdsAndLabels_neverCollide() {
        val defaults = ReaderPreferences()
        assertEquals(OfflineNeuralEngine.KOKORO, defaults.offlineNeuralEngine)
        assertEquals("kokoro_heart", defaults.activeOfflineVoiceId())
        assertEquals("Heart", defaults.activeOfflineVoiceDisplayName())

        val pocketPrefs = defaults.copy(
            offlineNeuralEngine = OfflineNeuralEngine.POCKET,
            pocketVoice = PocketVoicePersona.BRIA
        )
        assertEquals("pocket_bria", pocketPrefs.activeOfflineVoiceId())
        assertEquals("Bria", pocketPrefs.activeOfflineVoiceDisplayName())

        val kittenPrefs = defaults.copy(
            offlineNeuralEngine = OfflineNeuralEngine.KITTEN,
            kittenVoice = KittenVoicePersona.LEO
        )
        assertEquals("kitten_leo", kittenPrefs.activeOfflineVoiceId())
        assertEquals("Leo", kittenPrefs.activeOfflineVoiceDisplayName())

        assertEquals(
            "kokoro_george",
            KokoroBookProcessor.voiceIdFor(
                OfflineNeuralEngine.KOKORO,
                KokoroVoicePersona.GEORGE,
                PocketVoicePersona.BRIA,
                KittenVoicePersona.BELLA
            )
        )
        assertEquals(
            "pocket_french_accent",
            KokoroBookProcessor.voiceIdFor(
                OfflineNeuralEngine.POCKET,
                KokoroVoicePersona.HEART,
                PocketVoicePersona.FRENCH_ACCENT,
                KittenVoicePersona.BELLA
            )
        )
        assertEquals(
            "kitten_bella",
            KokoroBookProcessor.voiceIdFor(
                OfflineNeuralEngine.KITTEN,
                KokoroVoicePersona.HEART,
                PocketVoicePersona.BRIA,
                KittenVoicePersona.BELLA
            )
        )
    }

    @Test
    fun optimalThreadsForAllEngines_stayWithinBigCoreBudget() {
        assertEquals(2, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.POCKET, 2))
        assertEquals(2, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.POCKET, 4))
        assertEquals(3, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.POCKET, 8))

        for (engine in listOf(OfflineNeuralEngine.KOKORO, OfflineNeuralEngine.KITTEN)) {
            assertEquals(2, KokoroTtsEngine.computeOptimalThreadsFor(engine, 2))
            assertEquals(3, KokoroTtsEngine.computeOptimalThreadsFor(engine, 4))
            assertEquals(4, KokoroTtsEngine.computeOptimalThreadsFor(engine, 8))
        }
    }

    @Test
    fun pocketReferenceAudio_capsAtTenSecondsAndPreservesShorterClips() {
        assertEquals(10.0f, KokoroTtsEngine.POCKET_MAX_REF_AUDIO_SECONDS, 0.001f)
        assertEquals(3, KokoroTtsEngine.POCKET_DEFAULT_NUM_STEPS)

        val sampleRate = 24_000
        val fortySeconds = FloatArray(sampleRate * 40) { it.toFloat() }
        val trimmed = KokoroTtsEngine.trimReferenceAudio(fortySeconds, sampleRate, maxSeconds = 10.0f)
        assertEquals(sampleRate * 10, trimmed.size)
        assertEquals(0.0f, trimmed[0], 0.0001f)

        val fiveSeconds = FloatArray(sampleRate * 5) { 0.5f }
        val kept = KokoroTtsEngine.trimReferenceAudio(fiveSeconds, sampleRate, maxSeconds = 10.0f)
        assertEquals(fiveSeconds.size, kept.size)
    }

    @Test
    fun liveParagraphGuard_keepsForegroundAndLivePriorityHeldUntilReleased() {
        val engine = KokoroTtsEngine()
        assertFalse(engine.hasForegroundWaiter)
        assertFalse(engine.isLiveNarrationBusy)

        engine.markLiveParagraphActive(true)
        assertTrue(engine.hasForegroundWaiter)
        assertTrue(engine.isLiveNarrationBusy)

        engine.markLiveParagraphActive(false)
        assertFalse(engine.hasForegroundWaiter)
        assertFalse(engine.isLiveNarrationBusy)

        // Never underflows on duplicate release calls
        engine.markLiveParagraphActive(false)
        assertFalse(engine.hasForegroundWaiter)
        assertFalse(engine.isLiveNarrationBusy)
    }
}
