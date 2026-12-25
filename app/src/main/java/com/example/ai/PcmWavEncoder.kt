package com.example.ai

import java.nio.ByteBuffer
import java.nio.ByteOrder

object PcmWavEncoder {

    /**
     * If bytes are already a recognized container (WAV/RIFF, MP3/ID3, OGG), return as-is.
     * Otherwise wrap raw 16-bit mono little-endian PCM into a standard WAV container so
     * Android MediaPlayer can play it with PlaybackParams speed control.
     */
    fun ensurePlayableAudio(rawBytes: ByteArray, mimeType: String?): ByteArray {
        if (rawBytes.size >= 4) {
            val h0 = rawBytes[0].toInt().toChar()
            val h1 = rawBytes[1].toInt().toChar()
            val h2 = rawBytes[2].toInt().toChar()
            val h3 = rawBytes[3].toInt().toChar()
            val magic = "$h0$h1$h2$h3"
            if (magic == "RIFF" || magic == "OggS" || magic == "fLaC" ||
                (rawBytes[0] == 'I'.code.toByte() && rawBytes[1] == 'D'.code.toByte() && rawBytes[2] == '3'.code.toByte()) ||
                (rawBytes[0] == 0xFF.toByte() && (rawBytes[1].toInt() and 0xE0) == 0xE0)
            ) {
                return rawBytes
            }
        }

        val sampleRate = parseSampleRate(mimeType) ?: 24000
        return wrapPcm16MonoAsWav(rawBytes, sampleRate)
    }

    private fun parseSampleRate(mimeType: String?): Int? {
        if (mimeType.isNullOrBlank()) return null
        val match = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE).find(mimeType)
        return match?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 8000..96000 }
    }

    fun wrapPcm16MonoAsWav(pcmBytes: ByteArray, sampleRate: Int = 24000): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmBytes.size
        val chunkSize = 36 + dataSize

        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(chunkSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16) // PCM subchunk size
        buffer.putShort(1) // AudioFormat = PCM
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        buffer.put(pcmBytes)
        return buffer.array()
    }
}
