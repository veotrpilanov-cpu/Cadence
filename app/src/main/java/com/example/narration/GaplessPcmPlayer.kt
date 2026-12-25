package com.example.narration

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.example.ai.KokoroPcmChunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val PCM_PLAYER_TAG = "GaplessPcmPlayer"
private const val WRITE_SLICE_BYTES = 4096

/**
 * Persistent streaming AudioTrack player for Kokoro-82M PCM16 utterances.
 * Keeping the track open across consecutive sentences and paragraphs eliminates
 * MediaPlayer teardown/re-prepare gaps so transitions sound continuous and natural.
 */
class GaplessPcmPlayer {

    private val lock = Any()
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = 0
    private var currentVolume = 1.0f
    private var bufferMultiplier = 6
    private var minBufferBytes = 48 * 1024
    private var lastLoggedUnderruns = 0

    fun configureForProfile(multiplier: Int, minBytes: Int) {
        synchronized(lock) {
            val safeMult = multiplier.coerceIn(4, 12)
            val safeMin = minBytes.coerceIn(16 * 1024, 128 * 1024)
            if (bufferMultiplier != safeMult || minBufferBytes != safeMin) {
                bufferMultiplier = safeMult
                minBufferBytes = safeMin
                // Recreate lazily on next playback so active audio isn't interrupted.
            }
        }
    }

    suspend fun playChunk(chunk: KokoroPcmChunk): Boolean = withContext(Dispatchers.IO) {
        val data = chunk.pcm16
        if (data.isEmpty() || chunk.sampleRate <= 0) return@withContext false

        val track = try {
            ensureTrack(chunk.sampleRate)
        } catch (e: Throwable) {
            Log.e(PCM_PLAYER_TAG, "Failed to initialize AudioTrack", e)
            return@withContext false
        }

        try {
            synchronized(lock) {
                if (audioTrack !== track) return@withContext false
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
            }

            var offset = 0
            while (offset < data.size) {
                ensureActive()
                val toWrite = minOf(WRITE_SLICE_BYTES, data.size - offset)
                val written = synchronized(lock) {
                    if (audioTrack !== track) return@withContext false
                    track.write(data, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                }
                if (written < 0) {
                    Log.w(PCM_PLAYER_TAG, "AudioTrack write returned error $written")
                    return@withContext false
                }
                if (written == 0) {
                    return@withContext false
                }
                offset += written
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val underruns = runCatching { track.underrunCount }.getOrDefault(lastLoggedUnderruns)
                if (underruns > lastLoggedUnderruns) {
                    Log.w(PCM_PLAYER_TAG, "AudioTrack underrun count increased: $lastLoggedUnderruns -> $underruns")
                    lastLoggedUnderruns = underruns
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(PCM_PLAYER_TAG, "AudioTrack streaming error", e)
            false
        }
    }

    /**
     * Inserts a short natural breath pause without closing the AudioTrack.
     */
    suspend fun playSilenceMs(sampleRate: Int, durationMs: Int) {
        if (sampleRate <= 0 || durationMs <= 0) return
        val sampleCount = (sampleRate.toLong() * durationMs / 1000L).toInt().coerceAtLeast(1)
        val silence = KokoroPcmChunk(ByteArray(sampleCount * 2), sampleRate)
        playChunk(silence)
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        synchronized(lock) {
            currentVolume = clamped
            runCatching { audioTrack?.setVolume(clamped) }
        }
    }

    fun pauseAndFlush() {
        synchronized(lock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            val track = audioTrack
            audioTrack = null
            currentSampleRate = 0
            lastLoggedUnderruns = 0
            if (track != null) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                    }
                    track.flush()
                    track.release()
                }
            }
        }
    }

    private fun ensureTrack(sampleRate: Int): AudioTrack = synchronized(lock) {
        val existing = audioTrack
        if (existing != null &&
            currentSampleRate == sampleRate &&
            existing.state == AudioTrack.STATE_INITIALIZED
        ) {
            return existing
        }
        runCatching { existing?.release() }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        // Adaptive deep buffer (~1.0s-1.4s at 24 kHz mono PCM16) cushions low-end CPU jitter.
        val bufferSize = (minBuf * bufferMultiplier).coerceAtLeast(minBufferBytes)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                attributes,
                format,
                bufferSize,
                AudioTrack.MODE_STREAM,
                android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        }
        check(created.state == AudioTrack.STATE_INITIALIZED) {
            "AudioTrack failed to initialize for sampleRate=$sampleRate"
        }
        runCatching { created.setVolume(currentVolume) }
        lastLoggedUnderruns = 0
        audioTrack = created
        currentSampleRate = sampleRate
        created
    }
}
