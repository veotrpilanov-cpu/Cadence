package com.example.ai

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Raw mono signed 16-bit PCM audio ready for direct gapless streaming into AudioTrack.
 */
data class KokoroPcmChunk(
    val pcm16: ByteArray,
    val sampleRate: Int
) {
    val sizeBytes: Int get() = pcm16.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KokoroPcmChunk) return false
        return sampleRate == other.sampleRate && pcm16.contentEquals(other.pcm16)
    }

    override fun hashCode(): Int {
        var result = pcm16.contentHashCode()
        result = 31 * result + sampleRate
        return result
    }
}

data class KokoroCacheKey(
    val bookId: Long,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val voiceId: String,
    val speedBucket: Int,
    val prosodyRateBucket: Int,
    val expressivenessName: String,
    val textHash: Int
) {
    companion object {
        fun of(
            bookId: Long,
            chapterIndex: Int,
            paragraphIndex: Int,
            voiceId: String,
            baseSpeed: Float,
            prosodyRate: Float,
            expressivenessName: String,
            text: String
        ): KokoroCacheKey = KokoroCacheKey(
            bookId = bookId,
            chapterIndex = chapterIndex,
            paragraphIndex = paragraphIndex,
            voiceId = voiceId,
            speedBucket = (baseSpeed * 20f).roundToInt(),
            prosodyRateBucket = (prosodyRate * 20f).roundToInt(),
            expressivenessName = expressivenessName,
            textHash = text.trim().hashCode()
        )
    }
}

/**
 * Thread-safe bounded LRU cache holding pre-synthesized Kokoro PCM16 paragraphs in memory.
 * At 24 kHz mono 16-bit (~48 KB/s), 24 MB holds ~8 minutes of instant, zero-disk-IO narration.
 */
class KokoroPrefetchCache(
    maxBytes: Long = DEFAULT_MAX_BYTES
) {
    companion object {
        const val DEFAULT_MAX_BYTES = 20L * 1024L * 1024L
    }

    private val lock = Any()
    private val entries = LinkedHashMap<KokoroCacheKey, KokoroPcmChunk>(16, 0.75f, true)
    private var maxBytesLimit = maxBytes.coerceAtLeast(1L)
    private var totalBytes = 0L

    fun maxBytes(): Long = synchronized(lock) { maxBytesLimit }

    fun setMaxBytes(newMaxBytes: Long) = synchronized(lock) {
        maxBytesLimit = newMaxBytes.coerceAtLeast(1L)
        evictToLocked(maxBytesLimit)
    }

    fun trimTo(targetMaxBytes: Long) = synchronized(lock) {
        evictToLocked(targetMaxBytes.coerceAtLeast(0L))
    }

    fun get(key: KokoroCacheKey): KokoroPcmChunk? = synchronized(lock) {
        entries[key]
    }

    fun contains(key: KokoroCacheKey): Boolean = synchronized(lock) {
        entries.containsKey(key)
    }

    fun put(key: KokoroCacheKey, chunk: KokoroPcmChunk) {
        val bytes = chunk.sizeBytes.toLong()
        synchronized(lock) {
            if (bytes <= 0L || bytes > maxBytesLimit) return
            val previous = entries.put(key, chunk)
            if (previous != null) {
                totalBytes -= previous.sizeBytes.toLong()
            }
            totalBytes += bytes
            evictToLocked(maxBytesLimit)
        }
    }

    private fun evictToLocked(limitBytes: Long) {
        val iterator = entries.entries.iterator()
        while (totalBytes > limitBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            totalBytes -= eldest.value.sizeBytes.toLong()
            iterator.remove()
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        totalBytes = 0L
    }

    fun sizeBytes(): Long = synchronized(lock) { totalBytes }

    fun entryCount(): Int = synchronized(lock) { entries.size }
}

/**
 * Trims excessive leading/trailing dead air from Kokoro utterances and adds micro-fades so
 * consecutive sentences and paragraphs join seamlessly without pops or awkward pauses.
 */
object KokoroPcmProcessor {
    fun trimSilence(
        samples: FloatArray,
        sampleRate: Int,
        threshold: Float = 0.004f,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90
    ): FloatArray {
        if (samples.isEmpty() || sampleRate <= 0) return samples
        var firstVoiced = -1
        for (i in samples.indices) {
            if (abs(samples[i]) >= threshold) {
                firstVoiced = i
                break
            }
        }
        if (firstVoiced < 0) return samples

        var lastVoiced = firstVoiced
        for (i in samples.lastIndex downTo firstVoiced) {
            if (abs(samples[i]) >= threshold) {
                lastVoiced = i
                break
            }
        }

        val leadPadSamples = (sampleRate.toLong() * leadPadMs / 1000L).toInt()
        val tailPadSamples = (sampleRate.toLong() * tailPadMs / 1000L).toInt()
        val start = (firstVoiced - leadPadSamples).coerceAtLeast(0)
        val endExclusive = (lastVoiced + 1 + tailPadSamples).coerceAtMost(samples.size)

        if (start == 0 && endExclusive == samples.size) return samples
        return samples.copyOfRange(start, endExclusive)
    }

    fun applyMicroFades(
        samples: FloatArray,
        sampleRate: Int,
        fadeMs: Int = 8
    ): FloatArray {
        if (samples.size < 4 || sampleRate <= 0 || fadeMs <= 0) return samples
        val fadeSamples = (sampleRate.toLong() * fadeMs / 1000L)
            .toInt()
            .coerceIn(1, samples.size / 2)
        val out = samples.copyOf()
        for (i in 0 until fadeSamples) {
            val gain = i.toFloat() / fadeSamples.toFloat()
            out[i] *= gain
            out[out.lastIndex - i] *= gain
        }
        return out
    }

    fun findVoicedBounds(
        samples: FloatArray,
        sampleRate: Int,
        threshold: Float = 0.004f,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90
    ): IntRange {
        if (samples.isEmpty() || sampleRate <= 0) return IntRange.EMPTY
        var firstVoiced = -1
        for (i in samples.indices) {
            if (abs(samples[i]) >= threshold) {
                firstVoiced = i
                break
            }
        }
        if (firstVoiced < 0) return samples.indices

        var lastVoiced = firstVoiced
        for (i in samples.lastIndex downTo firstVoiced) {
            if (abs(samples[i]) >= threshold) {
                lastVoiced = i
                break
            }
        }

        val leadPadSamples = (sampleRate.toLong() * leadPadMs / 1000L).toInt()
        val tailPadSamples = (sampleRate.toLong() * tailPadMs / 1000L).toInt()
        val start = (firstVoiced - leadPadSamples).coerceAtLeast(0)
        val endExclusive = (lastVoiced + 1 + tailPadSamples).coerceAtMost(samples.size)
        return start until endExclusive
    }

    /**
     * Trims leading/trailing dead air, applies linear micro-fades, and encodes directly
     * into little-endian signed 16-bit PCM bytes in a single pass with zero extra array copies.
     */
    fun processAndEncodePcm16(
        samples: FloatArray,
        sampleRate: Int,
        threshold: Float = 0.004f,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90,
        fadeMs: Int = 8
    ): ByteArray {
        val range = findVoicedBounds(samples, sampleRate, threshold, leadPadMs, tailPadMs)
        if (range.isEmpty()) return ByteArray(0)
        val start = range.first
        val length = range.last - start + 1
        val fadeSamples = if (length >= 4 && sampleRate > 0 && fadeMs > 0) {
            (sampleRate.toLong() * fadeMs / 1000L).toInt().coerceIn(1, length / 2)
        } else {
            0
        }

        val out = ByteArray(length * 2)
        var outIdx = 0
        for (offset in 0 until length) {
            var s = samples[start + offset]
            if (fadeSamples > 0) {
                if (offset < fadeSamples) {
                    s *= offset.toFloat() / fadeSamples.toFloat()
                } else if (offset >= length - fadeSamples) {
                    s *= (length - 1 - offset).toFloat() / fadeSamples.toFloat()
                }
            }
            val clamped = s.coerceIn(-1.0f, 1.0f)
            val pcmVal = (clamped * 32767.0f).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[outIdx++] = (pcmVal and 0xFF).toByte()
            out[outIdx++] = ((pcmVal shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun processForSeamlessPlayback(
        samples: FloatArray,
        sampleRate: Int,
        leadPadMs: Int = 35,
        tailPadMs: Int = 90
    ): FloatArray {
        val trimmed = trimSilence(
            samples = samples,
            sampleRate = sampleRate,
            leadPadMs = leadPadMs,
            tailPadMs = tailPadMs
        )
        return applyMicroFades(trimmed, sampleRate)
    }
}

/**
 * Splits long uncached paragraphs into natural sentence chunks so cold-start Kokoro playback
 * begins speaking after just the first sentence while the rest synthesize in parallel.
 */
object KokoroSentenceSplitter {
    private val commonAbbreviations = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e", "u.s", "u.k"
    )

    fun splitForFastStart(
        text: String,
        minFirstChars: Int = 24,
        maxChunkChars: Int = 180
    ): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChunkChars) return listOf(clean)

        val sentences = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < clean.length) {
            val c = clean[i]
            val isTerminator = c == '.' || c == '!' || c == '?' || c == ';'
            if (isTerminator) {
                var end = i + 1
                // Consume trailing closing quotes/brackets with the sentence terminator.
                while (end < clean.length && clean[end] in "\"'”’)]") {
                    end++
                }
                val hasBreakAfter = end >= clean.length || clean[end].isWhitespace()
                if (hasBreakAfter && !isAbbreviationBeforeDot(clean, i)) {
                    val piece = clean.substring(start, end).trim()
                    if (piece.isNotEmpty()) {
                        sentences.add(piece)
                    }
                    start = end
                    while (start < clean.length && clean[start].isWhitespace()) {
                        start++
                    }
                    i = start
                    continue
                }
            }
            i++
        }
        if (start < clean.length) {
            val tail = clean.substring(start).trim()
            if (tail.isNotEmpty()) sentences.add(tail)
        }
        if (sentences.size <= 1) return listOf(clean)

        // Merge overly short leading sentence into the second chunk for smooth cadence.
        val merged = mutableListOf<String>()
        for (sentence in sentences) {
            if (merged.isNotEmpty() && merged.last().length < minFirstChars) {
                merged[merged.lastIndex] = "${merged.last()} $sentence"
            } else {
                merged.add(sentence)
            }
        }
        return merged
    }

    private fun isAbbreviationBeforeDot(text: String, dotIndex: Int): Boolean {
        if (text[dotIndex] != '.') return false
        var wordStart = dotIndex - 1
        while (wordStart >= 0 && (text[wordStart].isLetter() || text[wordStart] == '.')) {
            wordStart--
        }
        val token = text.substring(wordStart + 1, dotIndex).lowercase()
        if (token.isEmpty()) return false
        if (token in commonAbbreviations) return true
        // Single-letter initial (e.g. "J. R. R. Tolkien")
        return token.length == 1 && token[0].isLetter()
    }
}
