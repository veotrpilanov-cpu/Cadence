package com.example.ai

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.data.ExpressivenessLevel
import com.example.data.ProsodySegmentEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

private const val TAG = "OfflineTtsPlayer"

class OfflineTtsPlayer(private val context: Context) : TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var readyDeferred = CompletableDeferred<Boolean>()
    private var isInitialized = false

    @Volatile
    private var isCancelled = false

    init {
        initEngine()
    }

    private fun initEngine() {
        try {
            readyDeferred = CompletableDeferred()
            tts = TextToSpeech(context.applicationContext, this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to construct Android TextToSpeech", e)
            readyDeferred.complete(false)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts
            if (engine != null) {
                val langResult = engine.setLanguage(Locale.getDefault())
                if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                    langResult == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    engine.setLanguage(Locale.US)
                }
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                isInitialized = true
                readyDeferred.complete(true)
            } else {
                readyDeferred.complete(false)
            }
        } else {
            Log.e(TAG, "TextToSpeech init failed with status=$status")
            isInitialized = false
            readyDeferred.complete(false)
        }
    }

    suspend fun speakWithProsody(
        text: String,
        prosody: ProsodySegmentEntity,
        baseSpeed: Float,
        expressiveness: ExpressivenessLevel
    ): Boolean {
        isCancelled = false
        val ready = readyDeferred.await()
        val engine = tts
        if (!ready || engine == null || !isInitialized) {
            Log.w(TAG, "Offline TTS engine is not ready")
            return false
        }

        val intensity = expressiveness.intensityFactor
        val blendedRate = (1.0f + (prosody.rateMultiplier - 1.0f) * intensity) * baseSpeed
        val blendedPitch = (1.0f + prosody.pitchOffset * intensity).coerceIn(0.75f, 1.35f)

        // Break paragraph into clause/sentence chunks for natural breath pauses
        val sentences = splitIntoSentences(text)
        if (prosody.pauseBeforeMs > 0) {
            delay((prosody.pauseBeforeMs * 0.5f).toLong().coerceAtMost(350L))
        }

        for ((idx, sentence) in sentences.withIndex()) {
            if (isCancelled) return false
            val sentencePitchDelta = when {
                sentence.endsWith("?") -> 0.06f * intensity
                sentence.endsWith("!") -> 0.05f * intensity
                sentence.contains("—") -> -0.02f * intensity
                else -> 0f
            }
            val sentenceRateDelta = when {
                sentence.length > 140 -> -0.03f * intensity
                sentence.endsWith("!") -> 0.04f * intensity
                else -> 0f
            }

            withContext(Dispatchers.Main) {
                engine.setSpeechRate((blendedRate + sentenceRateDelta).coerceIn(0.55f, 2.5f))
                engine.setPitch((blendedPitch + sentencePitchDelta).coerceIn(0.72f, 1.4f))
            }

            val ok = speakSingleUtterance(engine, sentence)
            if (!ok || isCancelled) return false

            if (idx < sentences.lastIndex) {
                val pauseMs = when {
                    sentence.endsWith("…") || sentence.endsWith("...") -> 420L
                    sentence.endsWith("?") || sentence.endsWith("!") -> 300L
                    else -> 210L
                }
                delay((pauseMs / baseSpeed).toLong().coerceIn(80L, 600L))
            }
        }

        if (!isCancelled && prosody.pauseAfterMs > 0) {
            delay((prosody.pauseAfterMs * 0.65f / baseSpeed).toLong().coerceIn(120L, 700L))
        }
        return !isCancelled
    }

    private suspend fun speakSingleUtterance(engine: TextToSpeech, sentence: String): Boolean {
        val utteranceId = UUID.randomUUID().toString()
        return suspendCancellableCoroutine { cont ->
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (id == utteranceId && cont.isActive) {
                        cont.resume(true)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId && cont.isActive) {
                        cont.resume(false)
                    }
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId && cont.isActive) {
                        Log.e(TAG, "TTS utterance error code=$errorCode")
                        cont.resume(false)
                    }
                }
            })

            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
            }
            val result = engine.speak(sentence, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
            if (result != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resume(false)
            }

            cont.invokeOnCancellation {
                engine.stop()
            }
        }
    }

    private fun splitIntoSentences(text: String): List<String> {
        val raw = text.split(Regex("(?<=[.!?…])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return if (raw.isEmpty()) listOf(text) else raw
    }

    fun stop() {
        isCancelled = true
        runCatching { tts?.stop() }
    }

    fun release() {
        isCancelled = true
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isInitialized = false
    }
}
