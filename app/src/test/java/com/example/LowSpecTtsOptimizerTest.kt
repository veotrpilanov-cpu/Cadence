package com.example

import com.example.ai.AdaptivePocketRtfController
import com.example.ai.DevicePerformanceProfile
import com.example.ai.DevicePerformanceTier
import com.example.ai.KokoroCacheKey
import com.example.ai.KokoroPcmChunk
import com.example.ai.KokoroPrefetchCache
import com.example.ai.KokoroTtsEngine
import com.example.ai.PocketSpeedProfile
import com.example.ai.StreamingPcmJitterBuffer
import com.example.data.OfflineNeuralEngine
import com.example.data.ReaderPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LowSpecTtsOptimizerTest {

    @Test
    fun deviceProfile_classifiesLowSpecAndStandardAccurately() {
        // Typical 4 GB Android phone reports ~3.8-4.1 GB usable RAM after kernel reserve
        val fourGbOctaCore = DevicePerformanceProfile.classify(
            totalRamBytes = 3_900_000_000L,
            isLowRamDevice = false,
            availableCores = 8
        )
        assertEquals(DevicePerformanceTier.LOW_SPEC, fourGbOctaCore.tier)
        assertEquals(2, fourGbOctaCore.pocketThreads)
        assertEquals(2, fourGbOctaCore.pocketInitialNumSteps)
        assertEquals(6.0f, fourGbOctaCore.pocketMaxRefAudioSeconds, 0.001f)
        assertEquals(2, fourGbOctaCore.pocketVoiceCacheCapacity)
        assertEquals(8L * 1024L * 1024L, fourGbOctaCore.prefetchCacheMaxBytes)
        assertEquals(320, fourGbOctaCore.jitterPrebufferMs)
        assertFalse(fourGbOctaCore.allowEagerModelWarmup)
        assertFalse(fourGbOctaCore.allowLiveRollingChapterRender)
        assertTrue(fourGbOctaCore.backgroundParagraphCooldownMs > 0L)

        // Android Go / isLowRamDevice flag always selects LOW_SPEC even with larger nominal RAM
        val lowRamFlag = DevicePerformanceProfile.classify(
            totalRamBytes = 6_000_000_000L,
            isLowRamDevice = true,
            availableCores = 8
        )
        assertEquals(DevicePerformanceTier.LOW_SPEC, lowRamFlag.tier)

        // Quad-core budget CPU always selects LOW_SPEC
        val quadCore = DevicePerformanceProfile.classify(
            totalRamBytes = 6_000_000_000L,
            isLowRamDevice = false,
            availableCores = 4
        )
        assertEquals(DevicePerformanceTier.LOW_SPEC, quadCore.tier)

        // 8 GB octa-core selects STANDARD
        val standard = DevicePerformanceProfile.classify(
            totalRamBytes = 8_000_000_000L,
            isLowRamDevice = false,
            availableCores = 8
        )
        assertEquals(DevicePerformanceTier.STANDARD, standard.tier)
        assertEquals(3, standard.pocketThreads)
        assertEquals(3, standard.pocketInitialNumSteps)
        assertEquals(10.0f, standard.pocketMaxRefAudioSeconds, 0.001f)
        assertEquals(20L * 1024L * 1024L, standard.prefetchCacheMaxBytes)
        assertTrue(standard.allowEagerModelWarmup)
        assertTrue(standard.allowLiveRollingChapterRender)
        assertEquals(0L, standard.backgroundParagraphCooldownMs)

        // Unknown RAM (0) with 8 cores safely falls back to STANDARD
        val unknownRam = DevicePerformanceProfile.classify(
            totalRamBytes = 0L,
            isLowRamDevice = false,
            availableCores = 8
        )
        assertEquals(DevicePerformanceTier.STANDARD, unknownRam.tier)
    }

    @Test
    fun computeOptimalThreadsFor_respectsDeviceTierCaps() {
        val lowSpec = DevicePerformanceProfile.classify(3_800_000_000L, isLowRamDevice = false, availableCores = 8)
        val standard = DevicePerformanceProfile.classify(8_000_000_000L, isLowRamDevice = false, availableCores = 8)

        assertEquals(2, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.POCKET, 8, lowSpec))
        assertEquals(2, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.KITTEN, 8, lowSpec))
        assertEquals(3, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.KOKORO, 8, lowSpec))

        assertEquals(3, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.POCKET, 8, standard))
        assertEquals(4, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.KITTEN, 8, standard))
        assertEquals(4, KokoroTtsEngine.computeOptimalThreadsFor(OfflineNeuralEngine.KOKORO, 8, standard))
    }

    @Test
    fun adaptiveRtfController_stepsDownOnSlowReadingsAndRecoversWithHysteresis() {
        val controller = AdaptivePocketRtfController()
        val standard = DevicePerformanceProfile.classify(8_000_000_000L, isLowRamDevice = false, availableCores = 8)

        assertEquals(PocketSpeedProfile.AUTO, ReaderPreferences().pocketSpeedProfile)
        assertNull(controller.currentSmoothedRtf())
        assertEquals(3, controller.resolveSteps(PocketSpeedProfile.AUTO, standard, isForeground = true))

        // First slow reading (RTF = 1.15) does not drop immediately
        assertEquals(3, controller.recordMeasurement(elapsedMs = 2300, audioMs = 2000, device = standard))
        // Second consecutive slow reading drops 3 -> 2
        assertEquals(2, controller.recordMeasurement(elapsedMs = 2300, audioMs = 2000, device = standard))
        assertNotNull(controller.currentSmoothedRtf())

        // Two more slow readings drop 2 -> 1 (floor)
        assertEquals(2, controller.recordMeasurement(elapsedMs = 2400, audioMs = 2000, device = standard))
        assertEquals(1, controller.recordMeasurement(elapsedMs = 2400, audioMs = 2000, device = standard))
        // Cannot drop below MIN_STEPS = 1
        assertEquals(1, controller.recordMeasurement(elapsedMs = 3000, audioMs = 2000, device = standard))
        assertEquals(1, controller.recordMeasurement(elapsedMs = 3000, audioMs = 2000, device = standard))

        // Fixed profiles always bypass adaptive RTF steps
        assertEquals(5, controller.resolveSteps(PocketSpeedProfile.RICH, standard, isForeground = true))
        assertEquals(1, controller.resolveSteps(PocketSpeedProfile.ULTRA_FAST, standard, isForeground = true))
        assertEquals(2, controller.resolveSteps(PocketSpeedProfile.FAST, standard, isForeground = true))

        // Sustained fast readings (RTF = 0.25) bring EMA below 0.55 and step back up after 4 fast ticks
        var stepped = 1
        repeat(12) {
            stepped = controller.recordMeasurement(elapsedMs = 500, audioMs = 2000, device = standard)
        }
        assertTrue("Expected recovery above 1 step after sustained headroom, got $stepped", stepped >= 2)
        assertTrue("Expected AUTO never to exceed baseline ${standard.pocketInitialNumSteps}", stepped <= standard.pocketInitialNumSteps)
    }

    @Test
    fun adaptiveRtfController_ignoresTinyUtterancesAndRespectsLowSpecBaseline() {
        val controller = AdaptivePocketRtfController()
        val lowSpec = DevicePerformanceProfile.classify(3_500_000_000L, isLowRamDevice = false, availableCores = 8)

        assertEquals(2, controller.resolveSteps(PocketSpeedProfile.AUTO, lowSpec, isForeground = true))
        // Utterance shorter than 250ms is ignored to prevent noise spikes
        assertEquals(2, controller.recordMeasurement(elapsedMs = 1500, audioMs = 120, device = lowSpec))
        assertNull(controller.currentSmoothedRtf())

        // Fast readings never push LOW_SPEC AUTO above its baseline (2)
        repeat(10) {
            assertEquals(2, controller.recordMeasurement(elapsedMs = 400, audioMs = 2000, device = lowSpec))
        }
    }

    @Test
    fun jitterBuffer_trimsLeadingSilenceAndHoldsPrebufferCushion() {
        val sr = 24_000
        val jb = StreamingPcmJitterBuffer(sampleRate = sr, prebufferMs = 300, leadPadMs = 20)

        // 200ms of leading silence -> held quietly (only ~20ms onset retained)
        val silence200ms = ByteArray((sr * 200 / 1000) * 2)
        assertTrue(jb.offer(silence200ms).isEmpty())

        // 120ms of voiced audio -> speech starts, but total voiced + 20ms onset = ~140ms < 300ms cushion
        val voiced120ms = pcm16Constant(sr * 120 / 1000, sample = 2_000)
        assertTrue(jb.offer(voiced120ms).isEmpty())

        // Another 200ms of voiced audio -> crosses 300ms cushion and flushes immediately
        val voiced200ms = pcm16Constant(sr * 200 / 1000, sample = 2_000)
        val released = jb.offer(voiced200ms)
        val totalReleasedBytes = released.sumOf { it.size }
        val expectedMinBytes = (sr * 300 / 1000) * 2
        val expectedMaxBytes = (sr * 360 / 1000) * 2
        assertTrue("Expected cushion >= $expectedMinBytes bytes, got $totalReleasedBytes", totalReleasedBytes >= expectedMinBytes)
        assertTrue("Expected leading silence trimmed (<= $expectedMaxBytes bytes), got $totalReleasedBytes", totalReleasedBytes <= expectedMaxBytes)

        // Subsequent chunks flow straight through with zero extra buffering
        val tail = pcm16Constant(sr * 50 / 1000, sample = 1_500)
        val immediate = jb.offer(tail)
        assertEquals(1, immediate.size)
        assertEquals(tail.size, immediate[0].size)
        assertTrue(jb.drainFinal().isEmpty())
    }

    @Test
    fun jitterBuffer_flushesShortWordAndQuietFallbackOnDrainFinal() {
        val sr = 24_000
        val shortJb = StreamingPcmJitterBuffer(sampleRate = sr, prebufferMs = 320)
        val word = pcm16Constant(sr * 80 / 1000, sample = 3_000)
        assertTrue(shortJb.offer(word).isEmpty())
        val flushed = shortJb.drainFinal()
        assertEquals(word.size, flushed.sumOf { it.size })

        // Completely quiet chunk still emits retained lead silence instead of dropping audio entirely
        val quietJb = StreamingPcmJitterBuffer(sampleRate = sr, prebufferMs = 320, leadPadMs = 20)
        val quiet = ByteArray((sr * 100 / 1000) * 2)
        assertTrue(quietJb.offer(quiet).isEmpty())
        val fallback = quietJb.drainFinal()
        assertTrue("Expected quiet fallback audio on drainFinal()", fallback.sumOf { it.size } > 0)
    }

    @Test
    fun encodeFloatToPcm16_clampsMatchesExpectedAndRunsFastOnTenSeconds() {
        val samples = floatArrayOf(-2.0f, -1.0f, -0.5f, 0.0f, 0.5f, 1.0f, 2.5f)
        val pcm = StreamingPcmJitterBuffer.encodeFloatToPcm16(samples)
        assertEquals(samples.size * 2, pcm.size)
        assertEquals(-32767, readSample(pcm, 0))
        assertEquals(-32767, readSample(pcm, 1))
        assertEquals(-16383, readSample(pcm, 2))
        assertEquals(0, readSample(pcm, 3))
        assertEquals(16383, readSample(pcm, 4))
        assertEquals(32767, readSample(pcm, 5))
        assertEquals(32767, readSample(pcm, 6))

        // Odd-sized PCM16 buffer is safely truncated by StreamingPcmJitterBuffer without throwing
        val oddJb = StreamingPcmJitterBuffer(sampleRate = 24_000, prebufferMs = 0)
        val oddOut = oddJb.offer(byteArrayOf(0x00, 0x20, 0x7F))
        assertEquals(2, oddOut.sumOf { it.size })

        // 10 seconds at 24 kHz (240,000 samples) sanity benchmark
        val tenSeconds = FloatArray(240_000) { i -> ((i % 200) - 100) / 100f }
        val startNs = System.nanoTime()
        val encoded = StreamingPcmJitterBuffer.encodeFloatToPcm16(tenSeconds)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(480_000, encoded.size)
        assertTrue("PCM16 encoding 10s took unexpectedly long: ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun applyMicroFadesInPlace_fadesEdgesAndLeavesMiddleUntouched() {
        val sr = 24_000
        val sampleCount = sr * 100 / 1000 // 100ms
        val pcm = pcm16Constant(sampleCount, sample = 10_000)
        StreamingPcmJitterBuffer.applyMicroFadesInPlace(pcm, sampleRate = sr, fadeMs = 8)

        assertEquals(0, readSample(pcm, 0))
        assertEquals(0, readSample(pcm, sampleCount - 1))
        assertTrue(abs(readSample(pcm, 96)) in 4_000..6_000) // ~50% through 192-sample 8ms fade
        assertEquals(10_000, readSample(pcm, sampleCount / 2))
    }

    @Test
    fun prefetchCache_enforcesDynamicMaxBytesAndTrimTo() {
        val cache = KokoroPrefetchCache(maxBytes = 4L * 1024L * 1024L)
        val oneMb = 1024 * 1024
        fun key(p: Int) = KokoroCacheKey.of(1L, 0, p, "pocket_bria", 1.0f, 1.0f, "BALANCED", "p$p")

        cache.put(key(0), KokoroPcmChunk(ByteArray(oneMb), 24_000))
        cache.put(key(1), KokoroPcmChunk(ByteArray(oneMb), 24_000))
        cache.put(key(2), KokoroPcmChunk(ByteArray(oneMb), 24_000))
        assertTrue(cache.contains(key(0)))
        assertTrue(cache.contains(key(1)))
        assertTrue(cache.contains(key(2)))

        // Shrinking max bytes evicts oldest LRU entry (key 0)
        cache.setMaxBytes(2L * 1024L * 1024L)
        assertEquals(2L * 1024L * 1024L, cache.maxBytes())
        assertFalse(cache.contains(key(0)))
        assertTrue(cache.contains(key(1)))
        assertTrue(cache.contains(key(2)))

        // Touch key(1) so key(2) becomes eldest, then trimTo 1 MB
        assertNotNull(cache.get(key(1)))
        cache.trimTo(1L * 1024L * 1024L)
        assertTrue(cache.contains(key(1)))
        assertFalse(cache.contains(key(2)))
    }

    private fun pcm16Constant(sampleCount: Int, sample: Int): ByteArray {
        val out = ByteArray(sampleCount * 2)
        val lo = (sample and 0xFF).toByte()
        val hi = ((sample shr 8) and 0xFF).toByte()
        var i = 0
        while (i < out.size) {
            out[i] = lo
            out[i + 1] = hi
            i += 2
        }
        return out
    }

    private fun readSample(pcm16: ByteArray, index: Int): Int {
        val pos = index * 2
        return ((pcm16[pos + 1].toInt() shl 8) or (pcm16[pos].toInt() and 0xFF)).toShort().toInt()
    }
}
