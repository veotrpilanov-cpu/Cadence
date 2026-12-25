package com.example

import com.example.ai.KokoroCacheKey
import com.example.ai.KokoroPcmChunk
import com.example.ai.KokoroPcmProcessor
import com.example.ai.KokoroPrefetchCache
import com.example.ai.KokoroSentenceSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class KokoroSeamlessPipelineTest {

    @Test
    fun trimSilence_removesExcessLeadingAndTrailingDeadAirWithPadding() {
        val sampleRate = 1000 // 1 sample = 1 ms for crystal-clear assertions
        val samples = FloatArray(600) { 0f }
        for (i in 200 until 400) samples[i] = 0.5f

        val trimmed = KokoroPcmProcessor.trimSilence(
            samples = samples,
            sampleRate = sampleRate,
            threshold = 0.01f,
            leadPadMs = 35,
            tailPadMs = 90
        )

        // Expected range: [200 - 35, 400 + 90) => [165, 490) => 325 samples
        assertEquals(325, trimmed.size)
        // Voiced region should be preserved intact at offset 35..234
        assertEquals(0f, trimmed[0], 0.0001f)
        assertEquals(0.5f, trimmed[35], 0.0001f)
        assertEquals(0.5f, trimmed[234], 0.0001f)
        assertEquals(0f, trimmed.last(), 0.0001f)
    }

    @Test
    fun applyMicroFades_rampsEndpointsWithoutAlteringMiddle() {
        val sampleRate = 1000
        val samples = FloatArray(100) { 0.8f }
        val faded = KokoroPcmProcessor.applyMicroFades(samples, sampleRate, fadeMs = 10)

        assertEquals(0f, faded.first(), 0.0001f)
        assertEquals(0f, faded.last(), 0.0001f)
        assertTrue(abs(faded[5]) < 0.8f && abs(faded[5]) > 0.1f)
        assertEquals(0.8f, faded[50], 0.0001f)
    }

    @Test
    fun sentenceSplitter_keepsShortParagraphWholeAndSplitsLongRespectingAbbreviations() {
        val shortText = "Chapter Two. The morning was crisp and silent."
        assertEquals(listOf(shortText), KokoroSentenceSplitter.splitForFastStart(shortText, maxChunkChars = 180))

        val longText = "Dr. Miller stepped out onto the wet cobblestones and adjusted his coat against the wind. " +
            "Mr. Vance waited beneath the iron lamp with a folded letter tucked inside his glove. " +
            "Neither man spoke until the distant harbor bell finished ringing across the fog."
        val chunks = KokoroSentenceSplitter.splitForFastStart(longText, minFirstChars = 24, maxChunkChars = 120)
        assertEquals(3, chunks.size)
        assertTrue(chunks[0].startsWith("Dr. Miller"))
        assertTrue(chunks[1].startsWith("Mr. Vance"))
        assertTrue(chunks[2].startsWith("Neither man spoke"))
    }

    @Test
    fun sentenceSplitter_mergesTinyOpeningFragmentIntoNextSentence() {
        val text = "Wait! The lantern flickered violently as the heavy oak door creaked open into the corridor, " +
            "revealing a tall figure standing motionless near the spiral staircase while rain hammered outside."
        val chunks = KokoroSentenceSplitter.splitForFastStart(text, minFirstChars = 24, maxChunkChars = 100)
        assertEquals(1, chunks.size)
        assertTrue(chunks[0].startsWith("Wait! The lantern"))
    }

    @Test
    fun prefetchCache_evictsLeastRecentlyUsedAndDistinguishesSettings() {
        val cache = KokoroPrefetchCache(maxBytes = 20L)
        val k1 = KokoroCacheKey.of(1L, 0, 0, "HEART", 1.0f, 1.0f, "NATURAL", "First.")
        val k2 = KokoroCacheKey.of(1L, 0, 1, "HEART", 1.0f, 1.0f, "NATURAL", "Second.")
        val k3 = KokoroCacheKey.of(1L, 0, 2, "HEART", 1.0f, 1.0f, "NATURAL", "Third.")
        val kDifferentVoice = KokoroCacheKey.of(1L, 0, 0, "GEORGE", 1.0f, 1.0f, "NATURAL", "First.")

        cache.put(k1, KokoroPcmChunk(ByteArray(10), 24000))
        cache.put(k2, KokoroPcmChunk(ByteArray(10), 24000))
        // Touch k1 so k2 becomes the least-recently-used entry
        assertNotNull(cache.get(k1))
        assertFalse(cache.contains(kDifferentVoice))

        // Adding k3 (10 bytes) should evict k2 while preserving k1
        cache.put(k3, KokoroPcmChunk(ByteArray(10), 24000))
        assertNotNull(cache.get(k1))
        assertNull(cache.get(k2))
        assertNotNull(cache.get(k3))
        assertEquals(20L, cache.sizeBytes())
        assertEquals(2, cache.entryCount())
    }
}
