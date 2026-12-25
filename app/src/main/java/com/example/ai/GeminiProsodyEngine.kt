package com.example.ai

import android.util.Log
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.ProsodySegmentEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "GeminiProsodyEngine"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val CHAPTER_PRIMARY_TIMEOUT_MS = 55_000L
private const val CHAPTER_FALLBACK_TIMEOUT_MS = 70_000L
private const val TTS_FIRST_ATTEMPT_TIMEOUT_MS = 28_000L
private const val TTS_RETRY_TIMEOUT_MS = 38_000L
const val TTS_CHUNK_FIRST_TIMEOUT_MS = 65_000L
const val TTS_CHUNK_RETRY_TIMEOUT_MS = 85_000L
private const val TTS_MAX_TRANSIENT_RETRIES = 2

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|500|502|503|504)\\b")
private val RATE_LIMIT_REGEX = Regex("\\b429\\b|resource[\\s_]?exhausted|rate\\s*limit|too\\s*many\\s*requests|quota")
private val AUTH_OR_APP_CHECK_REGEX = Regex("\\b(?:401|403)\\b|app\\s*check|unauthenticated|permission[\\s_]?denied|invalid\\s*api\\s*key|forbidden")
private val BAD_REQUEST_REGEX = Regex("\\b400\\b|invalid[\\s_]?argument|malformed")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
    "internal error",
    "try again",
)

enum class AiFailureKind {
    RATE_LIMIT,
    TIMEOUT,
    NETWORK,
    APP_CHECK_OR_AUTH,
    EMPTY_AUDIO,
    BAD_REQUEST,
    UNKNOWN
}

data class AiFailureInfo(
    val kind: AiFailureKind,
    val isTransient: Boolean,
    val userMessage: String,
    val suggestedCooldownMs: Long
)

data class SynthesizedAudio(
    val wavBytes: ByteArray,
    val mimeType: String
)

/**
 * Pure Kotlin helpers for error classification, retry pacing, script construction,
 * JSON fence stripping, and multi-part audio merging. Kept separate for direct unit testing.
 */
object GeminiAiSupport {

    fun classifyFailure(error: Throwable?): AiFailureInfo {
        if (error == null) {
            return AiFailureInfo(
                kind = AiFailureKind.UNKNOWN,
                isTransient = true,
                userMessage = "Using device voice — AI narration temporarily unavailable",
                suggestedCooldownMs = 8_000L
            )
        }

        val message = buildFullErrorMessage(error).lowercase()

        if (error is QuotaExceededException || RATE_LIMIT_REGEX.containsMatchIn(message)) {
            return AiFailureInfo(
                kind = AiFailureKind.RATE_LIMIT,
                isTransient = true,
                userMessage = "AI rate limit reached (429) — using device voice briefly",
                suggestedCooldownMs = 15_000L
            )
        }

        if (error is RequestTimeoutException ||
            error is TimeoutCancellationException ||
            error is SocketTimeoutException ||
            "timed out" in message ||
            "timeout" in message ||
            "deadline exceeded" in message ||
            "deadline_exceeded" in message
        ) {
            return AiFailureInfo(
                kind = AiFailureKind.TIMEOUT,
                isTransient = true,
                userMessage = "AI voice timed out — using device voice for this passage",
                suggestedCooldownMs = 6_000L
            )
        }

        if (AUTH_OR_APP_CHECK_REGEX.containsMatchIn(message)) {
            return AiFailureInfo(
                kind = AiFailureKind.APP_CHECK_OR_AUTH,
                isTransient = false,
                userMessage = "AI request rejected (App Check/403) — check release signing & reCAPTCHA",
                suggestedCooldownMs = 60_000L
            )
        }

        if (error is UnknownHostException ||
            error is ConnectException ||
            error is IOException ||
            "unable to resolve host" in message ||
            "network" in message ||
            "connection reset" in message ||
            "broken pipe" in message
        ) {
            return AiFailureInfo(
                kind = AiFailureKind.NETWORK,
                isTransient = true,
                userMessage = "Network interrupted — using offline device voice",
                suggestedCooldownMs = 8_000L
            )
        }

        if ("no audio payload" in message || "empty response" in message) {
            return AiFailureInfo(
                kind = AiFailureKind.EMPTY_AUDIO,
                isTransient = true,
                userMessage = "AI returned empty audio — using device voice for this passage",
                suggestedCooldownMs = 4_000L
            )
        }

        if (BAD_REQUEST_REGEX.containsMatchIn(message)) {
            return AiFailureInfo(
                kind = AiFailureKind.BAD_REQUEST,
                isTransient = false,
                userMessage = "AI rejected passage request (400) — using device voice",
                suggestedCooldownMs = 10_000L
            )
        }

        val isTransientServer = error is ServerException && (
            TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in message }
            )
        if (isTransientServer || TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
            return AiFailureInfo(
                kind = AiFailureKind.NETWORK,
                isTransient = true,
                userMessage = "AI service busy — using device voice briefly",
                suggestedCooldownMs = 10_000L
            )
        }

        val brief = error.localizedMessage?.trim()?.take(60)?.ifBlank { null }
        val userMsg = if (brief != null) {
            "Using device voice ($brief)"
        } else {
            "Using offline expressive voice — AI narration unavailable"
        }
        return AiFailureInfo(
            kind = AiFailureKind.UNKNOWN,
            isTransient = false,
            userMessage = userMsg,
            suggestedCooldownMs = 12_000L
        )
    }

    fun retryDelayMs(kind: AiFailureKind, attemptIndex: Int): Long {
        val step = attemptIndex.coerceAtLeast(0)
        return when (kind) {
            AiFailureKind.RATE_LIMIT -> if (step == 0) 2_200L else 4_800L
            AiFailureKind.TIMEOUT, AiFailureKind.NETWORK -> if (step == 0) 900L else 2_200L
            AiFailureKind.EMPTY_AUDIO -> 400L
            else -> 0L
        }
    }

    fun computeCooldownMs(baseCooldownMs: Long, consecutiveFailures: Int): Long {
        val multiplier = when {
            consecutiveFailures <= 1 -> 1L
            consecutiveFailures == 2 -> 2L
            else -> 4L
        }
        return (baseCooldownMs * multiplier).coerceAtMost(60_000L)
    }

    fun stripJsonCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val withoutStart = trimmed.removePrefix("```").removePrefix("json").removePrefix("JSON").trimStart('\r', '\n', ' ')
        return if (withoutStart.endsWith("```")) {
            withoutStart.removeSuffix("```").trim()
        } else {
            withoutStart.trim()
        }
    }

    fun buildTtsScript(
        prosody: ProsodySegmentEntity,
        rawText: String,
        expressiveness: ExpressivenessLevel,
        usePlainFallback: Boolean = false,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels
    ): String {
        val cleanRaw = rawText.trim()
        if (usePlainFallback) {
            return cleanRaw
        }
        val safeProsody = TonePolicy.sanitizeProsody(prosody, enabledTones)
        val toneLabel = safeProsody.emotion.lowercase()
        val toneDescriptor = if (toneLabel == "tense") "measured, suspenseful" else toneLabel
        val cleanTagged = safeProsody.taggedScript.trim().ifBlank { cleanRaw }
        val cleanNote = safeProsody.deliveryNote.trim()
        return when (expressiveness) {
            ExpressivenessLevel.SUBTLE ->
                "Read aloud gently in a calm audiobook voice with a subtle $toneDescriptor tone (never harsh or aggressive): $cleanRaw"
            ExpressivenessLevel.BALANCED ->
                if (cleanNote.isNotBlank()) {
                    "Narrate this audiobook passage warmly and composedly ($cleanNote; never harsh or confrontational): $cleanTagged"
                } else {
                    "Narrate this audiobook passage warmly and composedly: $cleanTagged"
                }
            ExpressivenessLevel.DRAMATIC ->
                if (cleanNote.isNotBlank()) {
                    "Narrate as an engaging literary audiobook with rich, poised $toneDescriptor expression ($cleanNote; never harsh, angry, or attacking): $cleanTagged"
                } else {
                    "Narrate as an engaging literary audiobook with rich, poised $toneDescriptor expression (never harsh, angry, or attacking): $cleanTagged"
                }
        }
    }

    fun mergeAudioChunks(chunks: List<Pair<ByteArray, String>>): Pair<ByteArray, String>? {
        val valid = chunks.filter { (bytes, mime) ->
            bytes.isNotEmpty() && (mime.startsWith("audio/", ignoreCase = true) || mime.isBlank())
        }
        if (valid.isEmpty()) return null
        if (valid.size == 1) return valid.first()

        val firstMime = valid.first().second.ifBlank { "audio/L16;rate=24000" }
        val out = ByteArrayOutputStream()
        for ((bytes, _) in valid) {
            out.write(bytes)
        }
        return out.toByteArray() to firstMime
    }

    private fun buildFullErrorMessage(error: Throwable): String {
        val parts = mutableListOf<String>()
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 4) {
            current.message?.let { if (it.isNotBlank()) parts.add(it) }
            current = current.cause
            depth++
        }
        return parts.joinToString(" | ")
    }
}

class GeminiProsodyEngine {

    companion object {
        /**
         * Shared instance so live playback, prefetching, and batch chapter processing coordinate
         * through a single request gate and cached TTS model pool instead of spiking RPM/429s.
         */
        val shared: GeminiProsodyEngine by lazy { GeminiProsodyEngine() }
    }

    // Limit concurrent Gemini TTS calls to prevent 429 bursts when switching paragraphs or chapters.
    private val ttsRequestGate = Semaphore(permits = 1)
    private val ttsModels = ConcurrentHashMap<GeminiVoicePersona, GenerativeModel>()

    private val prosodySchema = Schema.obj(
        properties = mapOf(
            "emotion" to Schema.enumeration(
                values = listOf("Calm", "Warm", "Tense", "Joyful", "Melancholic", "Reflective"),
                description = "Primary emotional tone of the passage"
            ),
            "intensity" to Schema.double(
                description = "Emotional intensity from 0.25 (subtle) to 0.98 (heightened)"
            ),
            "weightedPhrases" to Schema.array(
                items = Schema.string(),
                description = "2 to 5 exact pivotal words or short phrases copied verbatim from the text that deserve semantic emphasis"
            ),
            "rateMultiplier" to Schema.double(
                description = "Suggested speaking rate multiplier between 0.85 and 1.15"
            ),
            "pitchOffset" to Schema.double(
                description = "Suggested pitch shift between -0.10 and 0.10"
            ),
            "pauseBeforeMs" to Schema.integer(
                description = "Suggested breath pause before speaking in milliseconds (100 to 600)"
            ),
            "pauseAfterMs" to Schema.integer(
                description = "Suggested lingering pause after speaking in milliseconds (250 to 900)"
            ),
            "deliveryNote" to Schema.string(
                description = "Brief 4-to-9 word narrator direction describing tone and cadence"
            ),
            "taggedScript" to Schema.string(
                description = "The exact passage text enriched with subtle inline audio cues like [warmly], [whispering], [pause], [thoughtfully], [urgent] placed naturally without altering or deleting any words of the original text"
            )
        )
    )

    private val analyzerInstruction = content {
        text(
            "You are an expert audiobook director analyzing a literary passage for expressive narration. " +
                "Identify the dominant emotional tone, semantic weight (exact key words/phrases copied verbatim from the input), " +
                "pacing, pitch bias, breath pauses, and a concise narrator delivery note. " +
                "For taggedScript, preserve every word of the original passage verbatim and insert only subtle bracketed " +
                "performance cues such as [thoughtfully], [warmly], [whispering], [softly], [urgent], [excited], or [pause] " +
                "where they genuinely enhance storytelling. Never summarize, rewrite, or drop words."
        )
    }

    private fun createAnalyzerModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = analyzerInstruction,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = prosodySchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryAnalyzer by lazy {
        // gemini-4-hydrogen requires ThinkingLevel.LOW (MINIMAL throws HTTP 400).
        createAnalyzerModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackAnalyzer by lazy {
        createAnalyzerModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    @OptIn(PublicPreviewAPI::class)
    private fun getOrCreateTtsModel(voicePersona: GeminiVoicePersona): GenerativeModel =
        ttsModels.computeIfAbsent(voicePersona) { persona ->
            Firebase.ai.generativeModel(
                modelName = "gemini-3.1-flash-tts-preview",
                generationConfig = generationConfig {
                    responseModalities = listOf(ResponseModality.AUDIO)
                    speechConfig = SpeechConfig(voice = Voice(persona.voiceId))
                }
            )
        }

    private val chapterProsodySchema = Schema.obj(
        properties = mapOf(
            "segments" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "paragraphIndex" to Schema.integer(description = "Exact paragraphIndex from the input array"),
                        "emotion" to Schema.enumeration(
                            values = listOf("Calm", "Warm", "Tense", "Joyful", "Melancholic", "Reflective"),
                            description = "Primary emotional tone of the paragraph"
                        ),
                        "intensity" to Schema.double(
                            description = "Emotional intensity from 0.25 (subtle) to 0.92 (heightened)"
                        ),
                        "weightedPhrases" to Schema.array(
                            items = Schema.string(),
                            description = "1 to 4 exact pivotal words or short phrases copied verbatim from the paragraph"
                        ),
                        "rateMultiplier" to Schema.double(
                            description = "Suggested speaking rate multiplier between 0.85 and 1.14"
                        ),
                        "pitchOffset" to Schema.double(
                            description = "Suggested pitch shift between -0.10 and 0.10"
                        ),
                        "pauseBeforeMs" to Schema.integer(
                            description = "Breath pause before speaking in milliseconds (100 to 600)"
                        ),
                        "pauseAfterMs" to Schema.integer(
                            description = "Lingering pause after speaking in milliseconds (250 to 900)"
                        ),
                        "deliveryNote" to Schema.string(
                            description = "Brief 4-to-9 word narrator direction"
                        ),
                        "taggedScript" to Schema.string(
                            description = "Exact paragraph text verbatim with subtle inline cues like [warmly], [thoughtfully], [softly], [pause]"
                        )
                    )
                ),
                description = "Prosody direction object for every input paragraphIndex"
            )
        )
    )

    private val chapterAnalyzerInstruction = content {
        text(
            "You are an expert audiobook director analyzing an entire chapter (or section batch) for consistent expressive narration. " +
                "Return one entry in `segments` for EVERY `paragraphIndex` provided, maintaining smooth emotional continuity across headings and prose. " +
                "Never skip, merge, summarize, or rewrite paragraphs inside `taggedScript`; preserve every original word verbatim and add only subtle bracketed performance cues. " +
                "Keep suspenseful passages composed and listener-friendly (never harsh, angry, or attacking)."
        )
    }

    private fun createChapterAnalyzerModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = chapterAnalyzerInstruction,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = chapterProsodySchema
                maxOutputTokens = 16384
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryChapterAnalyzer by lazy {
        createChapterAnalyzerModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackChapterAnalyzer by lazy {
        createChapterAnalyzerModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel = primaryAnalyzer,
        fallback: GenerativeModel = fallbackAnalyzer,
        primaryTimeoutMs: Long = PRIMARY_TIMEOUT_MS,
        fallbackTimeoutMs: Long = FALLBACK_TIMEOUT_MS,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(primaryTimeoutMs) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary prosody analyzer timed out; failing over to flash-lite", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val info = GeminiAiSupport.classifyFailure(e)
            if (!info.isTransient) throw e
            Log.w(TAG, "Primary prosody analyzer hit ${info.kind}; failing over to flash-lite", e)
        }
        return withTimeout(fallbackTimeoutMs) { block(fallback) }
    }

    suspend fun analyzeProsody(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        previousEmotion: String? = null,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels
    ): Result<ProsodySegmentEntity> {
        return try {
            val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
            val prompt = buildString {
                append("Allowed emotional tones: ").append(allowedTones.joinToString(", ")).append('\n')
                append("Avoid harsh, angry, or attacking directions; keep even suspenseful passages composed and listener-friendly.\n")
                if (!previousEmotion.isNullOrBlank()) {
                    append("Previous paragraph emotion: ").append(previousEmotion).append('\n')
                }
                append("Passage to direct:\n").append(text)
            }

            val rawOutput = runWithFallback { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                    }
                }
                buffer.toString()
            }

            val jsonString = GeminiAiSupport.stripJsonCodeFences(rawOutput)
            if (jsonString.isBlank()) {
                return Result.failure(IllegalStateException("Prosody model returned an empty response."))
            }

            val json = JSONObject(jsonString)
            val weightedList = mutableListOf<String>()
            val weightedArr = json.optJSONArray("weightedPhrases") ?: JSONArray()
            for (i in 0 until weightedArr.length()) {
                val phrase = weightedArr.optString(i).trim()
                if (phrase.isNotBlank()) weightedList.add(phrase)
            }

            val rawEntity = ProsodySegmentEntity(
                bookId = bookId,
                chapterIndex = chapterIndex,
                paragraphIndex = paragraphIndex,
                emotion = json.optString("emotion", "Reflective").ifBlank { "Reflective" },
                intensity = json.optDouble("intensity", 0.55).toFloat().coerceIn(0.25f, 0.92f),
                weightedPhrasesJson = JSONArray(weightedList).toString(),
                rateMultiplier = json.optDouble("rateMultiplier", 1.0).toFloat().coerceIn(0.84f, 1.14f),
                pitchOffset = json.optDouble("pitchOffset", 0.0).toFloat().coerceIn(-0.10f, 0.10f),
                pauseBeforeMs = json.optInt("pauseBeforeMs", 220).coerceIn(80, 700),
                pauseAfterMs = json.optInt("pauseAfterMs", 460).coerceIn(220, 1000),
                deliveryNote = json.optString("deliveryNote", "Balanced literary delivery").trim(),
                taggedScript = json.optString("taggedScript", text).ifBlank { text },
                source = "AI"
            )
            Result.success(TonePolicy.sanitizeProsody(rawEntity, allowedTones))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val info = GeminiAiSupport.classifyFailure(e)
            Log.e(TAG, "Prosody analysis failed [${info.kind}]: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Option 4: Analyzes an entire chapter's prosody and tagged script metadata in compact batches
     * (~1–2 AI calls per chapter instead of 1 per paragraph).
     */
    suspend fun analyzeChapterProsody(
        bookId: Long,
        chapterIndex: Int,
        chapterTitle: String,
        paragraphs: List<String>,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        existingByIndex: Map<Int, ProsodySegmentEntity> = emptyMap(),
        onBatchComplete: (Int, Int) -> Unit = { _, _ -> }
    ): Result<List<ProsodySegmentEntity>> {
        if (paragraphs.isEmpty()) return Result.success(emptyList())
        return try {
            val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
            val batches = ChapterProsodyPlanner.batchParagraphs(paragraphs)
            val collected = mutableListOf<ProsodySegmentEntity>()
            var lastEmotion: String? = null

            for ((batchIdx, batch) in batches.withIndex()) {
                currentCoroutineContext().ensureActive()
                val prompt = ChapterProsodyPlanner.buildBatchPrompt(
                    chapterTitle = chapterTitle,
                    batch = batch,
                    previousEmotion = lastEmotion,
                    enabledTones = allowedTones
                )
                val rawOutput = runWithFallback(
                    primary = primaryChapterAnalyzer,
                    fallback = fallbackChapterAnalyzer,
                    primaryTimeoutMs = CHAPTER_PRIMARY_TIMEOUT_MS,
                    fallbackTimeoutMs = CHAPTER_FALLBACK_TIMEOUT_MS
                ) { model ->
                    val buffer = StringBuilder()
                    model.generateContentStream(prompt).collect { chunk ->
                        val delta = chunk.text
                        if (!delta.isNullOrEmpty()) {
                            buffer.append(delta)
                        }
                    }
                    buffer.toString()
                }
                if (rawOutput.isBlank()) {
                    return Result.failure(IllegalStateException("Chapter prosody model returned an empty response."))
                }
                val parsed = ChapterProsodyPlanner.parseBatchResponse(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    batch = batch,
                    rawOutput = rawOutput,
                    enabledTones = allowedTones,
                    existingByIndex = existingByIndex
                )
                collected.addAll(parsed)
                lastEmotion = parsed.lastOrNull()?.emotion ?: lastEmotion
                onBatchComplete(batchIdx + 1, batches.size)
            }
            Result.success(collected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val info = GeminiAiSupport.classifyFailure(e)
            Log.e(TAG, "Chapter prosody analysis failed [${info.kind}]: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun synthesizeSpeech(
        prosody: ProsodySegmentEntity,
        rawText: String,
        voicePersona: GeminiVoicePersona,
        expressiveness: ExpressivenessLevel,
        enabledTones: Set<String> = NarrationTone.defaultEnabledLabels,
        firstAttemptTimeoutMs: Long = TTS_FIRST_ATTEMPT_TIMEOUT_MS,
        retryTimeoutMs: Long = TTS_RETRY_TIMEOUT_MS
    ): Result<SynthesizedAudio> {
        return ttsRequestGate.withPermit {
            val ttsModel = getOrCreateTtsModel(voicePersona)
            var lastError: Throwable? = null
            var usePlainScript = false

            for (attempt in 0..TTS_MAX_TRANSIENT_RETRIES) {
                currentCoroutineContext().ensureActive()
                val script = GeminiAiSupport.buildTtsScript(
                    prosody = prosody,
                    rawText = rawText,
                    expressiveness = expressiveness,
                    usePlainFallback = usePlainScript,
                    enabledTones = enabledTones
                )
                val timeoutMs = if (attempt == 0) firstAttemptTimeoutMs else retryTimeoutMs

                try {
                    val response = withTimeout(timeoutMs) {
                        ttsModel.generateContent(script)
                    }

                    val audioParts = response.candidates
                        .firstOrNull()
                        ?.content
                        ?.parts
                        ?.filterIsInstance<InlineDataPart>()
                        ?.filter { it.inlineData.isNotEmpty() }
                        ?.map { it.inlineData to it.mimeType }
                        .orEmpty()

                    val merged = GeminiAiSupport.mergeAudioChunks(audioParts)
                    if (merged == null) {
                        val emptyErr = IllegalStateException("TTS model returned no audio payload.")
                        lastError = emptyErr
                        if (!usePlainScript && attempt < TTS_MAX_TRANSIENT_RETRIES) {
                            Log.w(TAG, "TTS returned empty audio with tagged script; retrying with plain text")
                            usePlainScript = true
                            delay(GeminiAiSupport.retryDelayMs(AiFailureKind.EMPTY_AUDIO, attempt))
                            continue
                        }
                        return@withPermit Result.failure(emptyErr)
                    }

                    val (rawBytes, mimeType) = merged
                    val playableBytes = PcmWavEncoder.ensurePlayableAudio(rawBytes, mimeType)
                    return@withPermit Result.success(SynthesizedAudio(playableBytes, mimeType))
                } catch (e: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    lastError = e
                    val delayMs = GeminiAiSupport.retryDelayMs(AiFailureKind.TIMEOUT, attempt)
                    if (attempt < TTS_MAX_TRANSIENT_RETRIES) {
                        Log.w(TAG, "Gemini TTS attempt ${attempt + 1} timed out; retrying in ${delayMs}ms")
                        delay(delayMs)
                    } else {
                        Log.e(TAG, "Gemini TTS timed out after ${attempt + 1} attempts", e)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    val info = GeminiAiSupport.classifyFailure(e)
                    if (!info.isTransient || attempt >= TTS_MAX_TRANSIENT_RETRIES) {
                        Log.e(TAG, "Gemini TTS failed [${info.kind}] on attempt ${attempt + 1}: ${e.message}", e)
                        return@withPermit Result.failure(e)
                    }
                    val delayMs = GeminiAiSupport.retryDelayMs(info.kind, attempt)
                    Log.w(TAG, "Gemini TTS hit ${info.kind} on attempt ${attempt + 1}; retrying in ${delayMs}ms", e)
                    delay(delayMs)
                }
            }

            Result.failure(lastError ?: IllegalStateException("TTS synthesis failed after retries."))
        }
    }
}
