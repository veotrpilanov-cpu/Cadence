package com.example

import com.example.ai.AiFailureKind
import com.example.ai.GeminiAiSupport
import com.example.data.ExpressivenessLevel
import com.example.data.ProsodySegmentEntity
import kotlinx.coroutines.TimeoutCancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class GeminiAiSupportTest {

    private val sampleProsody = ProsodySegmentEntity(
        bookId = 1L,
        chapterIndex = 0,
        paragraphIndex = 0,
        emotion = "Warm",
        intensity = 0.72f,
        weightedPhrasesJson = "[\"lantern\",\"harbor\"]",
        rateMultiplier = 0.96f,
        pitchOffset = 0.02f,
        pauseBeforeMs = 200,
        pauseAfterMs = 480,
        deliveryNote = "Gentle warmth with unhurried phrasing",
        taggedScript = "[warmly] The lantern glowed over the harbor.",
        source = "AI"
    )

    @Test
    fun classifyFailure_detectsRateLimitErrors() {
        val info429 = GeminiAiSupport.classifyFailure(RuntimeException("HTTP 429: Too many requests"))
        assertEquals(AiFailureKind.RATE_LIMIT, info429.kind)
        assertTrue(info429.isTransient)
        assertTrue(info429.userMessage.contains("429"))

        val infoExhausted = GeminiAiSupport.classifyFailure(RuntimeException("RESOURCE_EXHAUSTED quota exceeded"))
        assertEquals(AiFailureKind.RATE_LIMIT, infoExhausted.kind)
        assertTrue(infoExhausted.isTransient)
    }

    @Test
    fun classifyFailure_detectsTimeoutErrors() {
        val infoSocket = GeminiAiSupport.classifyFailure(SocketTimeoutException("read timed out"))
        assertEquals(AiFailureKind.TIMEOUT, infoSocket.kind)
        assertTrue(infoSocket.isTransient)

        val infoDeadline = GeminiAiSupport.classifyFailure(RuntimeException("DEADLINE_EXCEEDED"))
        assertEquals(AiFailureKind.TIMEOUT, infoDeadline.kind)
        assertTrue(infoDeadline.isTransient)
    }

    @Test
    fun classifyFailure_detectsAppCheckAndAuthAsNonTransient() {
        val info403 = GeminiAiSupport.classifyFailure(RuntimeException("HTTP 403 App Check token is invalid"))
        assertEquals(AiFailureKind.APP_CHECK_OR_AUTH, info403.kind)
        assertFalse(info403.isTransient)
        assertTrue(info403.suggestedCooldownMs >= 60_000L)

        val info401 = GeminiAiSupport.classifyFailure(RuntimeException("401 UNAUTHENTICATED"))
        assertEquals(AiFailureKind.APP_CHECK_OR_AUTH, info401.kind)
        assertFalse(info401.isTransient)
    }

    @Test
    fun classifyFailure_detectsNetworkAndEmptyAudioAndBadRequest() {
        val infoNet = GeminiAiSupport.classifyFailure(UnknownHostException("firebasevertexai.googleapis.com"))
        assertEquals(AiFailureKind.NETWORK, infoNet.kind)
        assertTrue(infoNet.isTransient)

        val infoIo = GeminiAiSupport.classifyFailure(IOException("Connection reset by peer"))
        assertEquals(AiFailureKind.NETWORK, infoIo.kind)
        assertTrue(infoIo.isTransient)

        val infoEmpty = GeminiAiSupport.classifyFailure(IllegalStateException("TTS model returned no audio payload."))
        assertEquals(AiFailureKind.EMPTY_AUDIO, infoEmpty.kind)
        assertTrue(infoEmpty.isTransient)

        val infoBad = GeminiAiSupport.classifyFailure(RuntimeException("HTTP 400 INVALID_ARGUMENT"))
        assertEquals(AiFailureKind.BAD_REQUEST, infoBad.kind)
        assertFalse(infoBad.isTransient)
    }

    @Test
    fun classifyFailure_inspectsNestedCauseChain() {
        val wrapped = RuntimeException(
            "Request failed",
            IllegalStateException("Upstream failure", RuntimeException("HTTP 429 rate limit"))
        )
        val info = GeminiAiSupport.classifyFailure(wrapped)
        assertEquals(AiFailureKind.RATE_LIMIT, info.kind)
        assertTrue(info.isTransient)
    }

    @Test
    fun classifyFailure_handlesNullGracefully() {
        val info = GeminiAiSupport.classifyFailure(null)
        assertEquals(AiFailureKind.UNKNOWN, info.kind)
        assertTrue(info.isTransient)
        assertTrue(info.userMessage.isNotBlank())
    }

    @Test
    fun retryAndCooldownScaling_behaveAsExpected() {
        assertTrue(
            GeminiAiSupport.retryDelayMs(AiFailureKind.RATE_LIMIT, 1) >
                GeminiAiSupport.retryDelayMs(AiFailureKind.RATE_LIMIT, 0)
        )
        assertEquals(0L, GeminiAiSupport.retryDelayMs(AiFailureKind.APP_CHECK_OR_AUTH, 0))
        assertEquals(8_000L, GeminiAiSupport.computeCooldownMs(8_000L, 1))
        assertEquals(16_000L, GeminiAiSupport.computeCooldownMs(8_000L, 2))
        assertEquals(32_000L, GeminiAiSupport.computeCooldownMs(8_000L, 3))
        assertEquals(60_000L, GeminiAiSupport.computeCooldownMs(30_000L, 5))
    }

    @Test
    fun stripJsonCodeFences_removesMarkdownWrappers() {
        val fenced = """
            ```json
            {"emotion":"Warm","intensity":0.7}
            ```
        """.trimIndent()
        assertEquals("""{"emotion":"Warm","intensity":0.7}""", GeminiAiSupport.stripJsonCodeFences(fenced))

        val plain = """{"emotion":"Calm"}"""
        assertEquals(plain, GeminiAiSupport.stripJsonCodeFences(plain))
    }

    @Test
    fun buildTtsScript_supportsAllExpressivenessModesAndPlainFallback() {
        val raw = "The lantern glowed over the harbor."
        val plain = GeminiAiSupport.buildTtsScript(sampleProsody, raw, ExpressivenessLevel.DRAMATIC, usePlainFallback = true)
        assertEquals(raw, plain)

        val subtle = GeminiAiSupport.buildTtsScript(sampleProsody, raw, ExpressivenessLevel.SUBTLE)
        assertTrue(subtle.contains("warm"))
        assertTrue(subtle.contains(raw))

        val balanced = GeminiAiSupport.buildTtsScript(sampleProsody, raw, ExpressivenessLevel.BALANCED)
        assertTrue(balanced.contains("[warmly]"))
        assertTrue(balanced.contains(sampleProsody.deliveryNote))

        val dramatic = GeminiAiSupport.buildTtsScript(sampleProsody, raw, ExpressivenessLevel.DRAMATIC)
        assertTrue(dramatic.contains("poised"))
        assertTrue(dramatic.contains("never harsh"))
        assertTrue(dramatic.contains("[warmly]"))
    }

    @Test
    fun mergeAudioChunks_concatenatesAllValidAudioPartsAndSkipsEmptyOrNonAudio() {
        val merged = GeminiAiSupport.mergeAudioChunks(
            listOf(
                byteArrayOf(1, 2, 3) to "audio/L16;rate=24000",
                byteArrayOf() to "audio/L16;rate=24000",
                byteArrayOf(9, 9) to "text/plain",
                byteArrayOf(4, 5, 6) to "audio/L16;rate=24000"
            )
        )
        assertNotNull(merged)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), merged!!.first)
        assertEquals("audio/L16;rate=24000", merged.second)

        val empty = GeminiAiSupport.mergeAudioChunks(listOf(byteArrayOf(1, 2) to "image/png"))
        assertNull(empty)
    }
}
