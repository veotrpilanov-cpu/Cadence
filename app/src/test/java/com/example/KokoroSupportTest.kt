package com.example

import com.example.ai.FallbackPolicy
import com.example.ai.KokoroModelSpec
import com.example.ai.KokoroTtsEngine
import com.example.ai.OfflineFallbackChoice
import com.example.data.KokoroVoicePersona
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class KokoroSupportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun floatSamplesToPcm16_clampsAndEncodesLittleEndian() {
        val pcmBytes = KokoroTtsEngine.floatSamplesToPcm16(
            floatArrayOf(-2.0f, -1.0f, 0.0f, 0.5f, 1.0f, 2.0f)
        )
        assertEquals(12, pcmBytes.size)
        val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals((-32767).toShort(), buf.short)
        assertEquals((-32767).toShort(), buf.short)
        assertEquals(0.toShort(), buf.short)
        assertEquals((0.5f * 32767.0f).toInt().toShort(), buf.short)
        assertEquals(32767.toShort(), buf.short)
        assertEquals(32767.toShort(), buf.short)
    }

    @Test
    fun modelSpec_filtersArchiveEntriesStrictly() {
        assertTrue(KokoroModelSpec.shouldExtractEntry("model.int8.onnx"))
        assertTrue(KokoroModelSpec.shouldExtractEntry("voices.bin"))
        assertTrue(KokoroModelSpec.shouldExtractEntry("tokens.txt"))
        assertTrue(KokoroModelSpec.shouldExtractEntry("lexicon-us-en.txt"))
        assertTrue(KokoroModelSpec.shouldExtractEntry("lexicon-gb-en.txt"))
        assertTrue(KokoroModelSpec.shouldExtractEntry("espeak-ng-data/en_dict"))

        assertFalse(KokoroModelSpec.shouldExtractEntry("date-zh.fst"))
        assertFalse(KokoroModelSpec.shouldExtractEntry("dict/jieba.dict.utf8"))
        assertFalse(KokoroModelSpec.shouldExtractEntry("../escape.txt"))
        assertFalse(KokoroModelSpec.shouldExtractEntry("espeak-ng-data/../../evil"))
        assertFalse(KokoroModelSpec.shouldExtractEntry(""))
    }

    @Test
    fun modelSpec_blocksZipSlipPaths() {
        val root = tempFolder.newFolder("kokoro_root")
        val safeNested = File(root, "espeak-ng-data/en_dict")
        val escaped = File(root, "../outside.txt")
        assertTrue(KokoroModelSpec.isSafeExtractTarget(root, safeNested))
        assertFalse(KokoroModelSpec.isSafeExtractTarget(root, escaped))
    }

    @Test
    fun modelSpec_validatesDirectoryReadiness() {
        val modelDir = tempFolder.newFolder("kokoro-int8-multi-lang-v1_0")
        assertFalse(KokoroModelSpec.isModelDirectoryReady(modelDir))

        // Tiny placeholder files must fail readiness check
        File(modelDir, "model.int8.onnx").writeBytes(ByteArray(2_048))
        File(modelDir, "voices.bin").writeBytes(ByteArray(2_048))
        File(modelDir, "tokens.txt").writeBytes(ByteArray(687))
        assertFalse(KokoroModelSpec.isModelDirectoryReady(modelDir))

        // Full model.int8.onnx with tiny voices.bin still fails
        RandomAccessFile(File(modelDir, "model.int8.onnx"), "rw").use { it.setLength(10_500_000L) }
        val espeakDir = File(modelDir, "espeak-ng-data").apply { mkdirs() }
        File(espeakDir, "en_dict").writeBytes(ByteArray(128))
        assertFalse(KokoroModelSpec.isModelDirectoryReady(modelDir))

        // Valid voices.bin + real 687-byte tokens.txt + espeak-ng-data passes
        RandomAccessFile(File(modelDir, "voices.bin"), "rw").use { it.setLength(1_500_000L) }
        assertTrue(KokoroModelSpec.isModelDirectoryReady(modelDir))
        assertEquals(null, KokoroModelSpec.validateModelDirectory(modelDir))

        // Missing espeak-ng-data contents fails
        espeakDir.deleteRecursively()
        assertFalse(KokoroModelSpec.isModelDirectoryReady(modelDir))
    }

    @Test
    fun fallbackPolicy_respectsKokoroAndAndroidTtsToggle() {
        assertEquals(
            OfflineFallbackChoice.KOKORO_NEURAL,
            FallbackPolicy.chooseWhenAiUnavailable(kokoroReady = true, allowAndroidTtsFallback = false)
        )
        assertEquals(
            OfflineFallbackChoice.KOKORO_NEURAL,
            FallbackPolicy.chooseWhenAiUnavailable(kokoroReady = true, allowAndroidTtsFallback = true)
        )
        assertEquals(
            OfflineFallbackChoice.PAUSE_NO_FALLBACK,
            FallbackPolicy.chooseWhenAiUnavailable(kokoroReady = false, allowAndroidTtsFallback = false)
        )
        assertEquals(
            OfflineFallbackChoice.ANDROID_TTS,
            FallbackPolicy.chooseWhenAiUnavailable(kokoroReady = false, allowAndroidTtsFallback = true)
        )

        assertEquals(
            OfflineFallbackChoice.KOKORO_NEURAL,
            FallbackPolicy.chooseForOfflineMode(kokoroReady = true, allowAndroidTtsFallback = false)
        )
        assertEquals(
            OfflineFallbackChoice.KOKORO_NEURAL,
            FallbackPolicy.chooseForOfflineMode(kokoroReady = true, allowAndroidTtsFallback = true)
        )
        assertEquals(
            OfflineFallbackChoice.PAUSE_NO_FALLBACK,
            FallbackPolicy.chooseForOfflineMode(kokoroReady = false, allowAndroidTtsFallback = false)
        )
        assertEquals(
            OfflineFallbackChoice.ANDROID_TTS,
            FallbackPolicy.chooseForOfflineMode(kokoroReady = false, allowAndroidTtsFallback = true)
        )
    }

    @Test
    fun kokoroPreferencesAndVerifiedSpeakerIdsMatch() {
        val defaults = ReaderPreferences()
        assertFalse(defaults.allowAndroidTtsFallback)
        assertEquals("Offline Neural", VoiceMode.LOCAL_NEURAL.label)

        assertEquals(3, KokoroVoicePersona.HEART.speakerId)
        assertEquals(2, KokoroVoicePersona.BELLA.speakerId)
        assertEquals(16, KokoroVoicePersona.MICHAEL.speakerId)
        assertEquals(21, KokoroVoicePersona.EMMA.speakerId)
        assertEquals(25, KokoroVoicePersona.FABLE.speakerId)
        assertEquals(26, KokoroVoicePersona.GEORGE.speakerId)
    }
}
