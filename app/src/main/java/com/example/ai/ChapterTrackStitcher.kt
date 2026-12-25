package com.example.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ParagraphAudioTiming(
    val paragraphIndex: Int,
    val startMs: Long,
    val endMs: Long
)

data class StitchedChapterTrack(
    val outputFile: File,
    val totalDurationMs: Long,
    val sizeBytes: Long,
    val timings: List<ParagraphAudioTiming>
) {
    fun timingsToJson(): String {
        val arr = JSONArray()
        for (t in timings) {
            arr.put(
                JSONObject().apply {
                    put("p", t.paragraphIndex)
                    put("s", t.startMs)
                    put("e", t.endMs)
                }
            )
        }
        return arr.toString()
    }

    companion object {
        fun parseTimings(json: String?): List<ParagraphAudioTiming> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                (0 until arr.length()).map { i ->
                    val obj = arr.getJSONObject(i)
                    ParagraphAudioTiming(
                        paragraphIndex = obj.getInt("p"),
                        startMs = obj.getLong("s"),
                        endMs = obj.getLong("e")
                    )
                }
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * Concatenates per-paragraph WAV/PCM audio segments into a single continuous WAV audiobook track
 * for a chapter by streaming directly to disk (~24 KB peak RAM even for hour-long chapters),
 * preserving natural silence pauses and exact millisecond timings per paragraph.
 */
object ChapterTrackStitcher {

    private const val DEFAULT_SAMPLE_RATE = 24000
    private const val CHANNELS = 1
    private const val BYTES_PER_SAMPLE = 2
    private const val WAV_HEADER_SIZE = 44

    data class WavPart(
        val paragraphIndex: Int,
        val file: File,
        val pauseAfterMs: Int
    )

    fun stitch(parts: List<WavPart>, outputFile: File): StitchedChapterTrack? {
        val validParts = parts.filter { it.file.exists() && it.file.length() > WAV_HEADER_SIZE.toLong() }
        if (validParts.isEmpty()) return null

        val firstHeader = readWavLayout(validParts.first().file) ?: return null
        val targetSampleRate = firstHeader.sampleRate
        val bytesPerSecond = targetSampleRate.toLong() * CHANNELS * BYTES_PER_SAMPLE

        val tempOut = File(outputFile.parentFile, "${outputFile.name}.stitchtmp")
        outputFile.parentFile?.mkdirs()
        if (tempOut.exists()) tempOut.delete()

        val timings = mutableListOf<ParagraphAudioTiming>()
        val ioBuffer = ByteArray(16 * 1024)
        val zeroBuffer = ByteArray(8 * 1024)
        var totalPcmBytes = 0L

        return try {
            BufferedOutputStream(FileOutputStream(tempOut), 32 * 1024).use { out ->
                out.write(ByteArray(WAV_HEADER_SIZE))

                for ((idx, part) in validParts.withIndex()) {
                    val startMs = (totalPcmBytes * 1000L) / bytesPerSecond
                    val written = streamWavPcmToOutput(part.file, out, ioBuffer)
                    if (written <= 0L) continue
                    totalPcmBytes += written
                    val endMs = (totalPcmBytes * 1000L) / bytesPerSecond
                    timings.add(ParagraphAudioTiming(part.paragraphIndex, startMs, endMs))

                    val pauseMs = part.pauseAfterMs.coerceIn(150, 1200)
                    if (idx < validParts.lastIndex && pauseMs > 0) {
                        val silenceBytes = ((pauseMs.toLong() * bytesPerSecond) / 1000L)
                            .let { if (it % 2L != 0L) it + 1L else it }
                        writeSilence(out, silenceBytes, zeroBuffer)
                        totalPcmBytes += silenceBytes
                    }
                }
            }

            if (totalPcmBytes <= 0L || timings.isEmpty()) {
                tempOut.delete()
                return null
            }

            patchWavHeader(tempOut, totalPcmBytes, targetSampleRate)
            if (outputFile.exists()) outputFile.delete()
            if (!tempOut.renameTo(outputFile)) {
                tempOut.copyTo(outputFile, overwrite = true)
                tempOut.delete()
            }

            StitchedChapterTrack(
                outputFile = outputFile,
                totalDurationMs = (totalPcmBytes * 1000L) / bytesPerSecond,
                sizeBytes = outputFile.length(),
                timings = timings
            )
        } catch (t: Throwable) {
            tempOut.delete()
            throw t
        }
    }

    data class ChunkWavPart(
        val chunk: ChapterAudioChunker.AudioChunk,
        val file: File,
        val pauseAfterMs: Int
    )

    fun stitchChunks(parts: List<ChunkWavPart>, outputFile: File): StitchedChapterTrack? {
        val validParts = parts.filter { it.file.exists() && it.file.length() > WAV_HEADER_SIZE.toLong() }
        if (validParts.isEmpty()) return null

        val firstHeader = readWavLayout(validParts.first().file) ?: return null
        val targetSampleRate = firstHeader.sampleRate
        val bytesPerSecond = targetSampleRate.toLong() * CHANNELS * BYTES_PER_SAMPLE

        val tempOut = File(outputFile.parentFile, "${outputFile.name}.stitchtmp")
        outputFile.parentFile?.mkdirs()
        if (tempOut.exists()) tempOut.delete()

        val timings = mutableListOf<ParagraphAudioTiming>()
        val ioBuffer = ByteArray(16 * 1024)
        val zeroBuffer = ByteArray(8 * 1024)
        var totalPcmBytes = 0L

        return try {
            BufferedOutputStream(FileOutputStream(tempOut), 32 * 1024).use { out ->
                out.write(ByteArray(WAV_HEADER_SIZE))

                for ((idx, part) in validParts.withIndex()) {
                    val startMs = (totalPcmBytes * 1000L) / bytesPerSecond
                    val written = streamWavPcmToOutput(part.file, out, ioBuffer)
                    if (written <= 0L) continue
                    totalPcmBytes += written
                    val endMs = (totalPcmBytes * 1000L) / bytesPerSecond
                    val durationMs = (endMs - startMs).coerceAtLeast(1L)

                    timings.addAll(
                        ChapterAudioChunker.estimateParagraphTimings(
                            chunk = part.chunk,
                            chunkStartMs = startMs,
                            chunkDurationMs = durationMs
                        )
                    )

                    val pauseMs = part.pauseAfterMs.coerceIn(150, 1200)
                    if (idx < validParts.lastIndex && pauseMs > 0) {
                        val silenceBytes = ((pauseMs.toLong() * bytesPerSecond) / 1000L)
                            .let { if (it % 2L != 0L) it + 1L else it }
                        writeSilence(out, silenceBytes, zeroBuffer)
                        totalPcmBytes += silenceBytes
                    }
                }
            }

            if (totalPcmBytes <= 0L || timings.isEmpty()) {
                tempOut.delete()
                return null
            }

            patchWavHeader(tempOut, totalPcmBytes, targetSampleRate)
            if (outputFile.exists()) outputFile.delete()
            if (!tempOut.renameTo(outputFile)) {
                tempOut.copyTo(outputFile, overwrite = true)
                tempOut.delete()
            }

            StitchedChapterTrack(
                outputFile = outputFile,
                totalDurationMs = (totalPcmBytes * 1000L) / bytesPerSecond,
                sizeBytes = outputFile.length(),
                timings = timings
            )
        } catch (t: Throwable) {
            tempOut.delete()
            throw t
        }
    }

    /**
     * Parses a WAV file's header and returns its mono 16-bit PCM bytes (for single-paragraph reuse).
     */
    fun readPcm16FromWavFile(file: File): Pair<ByteArray, Int>? {
        if (!file.exists() || file.length() <= WAV_HEADER_SIZE.toLong()) return null
        val layout = readWavLayout(file) ?: return null
        if (layout.dataSize <= 0L) return null
        return runCatching {
            FileInputStream(file).use { input ->
                skipFully(input, layout.dataOffset.toLong())
                val len = layout.dataSize.toInt()
                val pcm = ByteArray(len)
                var readTotal = 0
                while (readTotal < len) {
                    val r = input.read(pcm, readTotal, len - readTotal)
                    if (r <= 0) break
                    readTotal += r
                }
                val even = readTotal - (readTotal % 2)
                if (even <= 0) null else pcm.copyOf(even) to layout.sampleRate
            }
        }.getOrNull()
    }

    private data class StreamingWavLayout(
        val sampleRate: Int,
        val dataOffset: Int,
        val dataSize: Long
    )

    private fun readWavLayout(file: File): StreamingWavLayout? {
        val totalLen = file.length()
        if (totalLen < WAV_HEADER_SIZE.toLong()) return null
        return runCatching {
            val headerLen = totalLen.coerceAtMost(4096L).toInt()
            val header = ByteArray(headerLen)
            FileInputStream(file).use { input ->
                var read = 0
                while (read < headerLen) {
                    val r = input.read(header, read, headerLen - read)
                    if (r <= 0) break
                    read += r
                }
                if (read < WAV_HEADER_SIZE) return@use null

                val isRiff = header[0] == 'R'.code.toByte() &&
                    header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
                if (!isRiff) {
                    val even = totalLen - (totalLen % 2L)
                    return@use StreamingWavLayout(DEFAULT_SAMPLE_RATE, 0, even)
                }

                val buf = ByteBuffer.wrap(header, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                var pos = 12
                var sampleRate = DEFAULT_SAMPLE_RATE
                var dataOffset = -1
                var dataSize = -1L

                while (pos + 8 <= read) {
                    val id = String(header, pos, 4, Charsets.US_ASCII)
                    val chunkSize = buf.getInt(pos + 4).toLong() and 0xFFFFFFFFL
                    val payloadStart = pos + 8
                    if (id == "fmt " && payloadStart + 8 <= read) {
                        sampleRate = buf.getInt(payloadStart + 4)
                            .takeIf { it in 8000..96000 } ?: DEFAULT_SAMPLE_RATE
                    } else if (id == "data") {
                        dataOffset = payloadStart
                        val maxAvailable = (totalLen - payloadStart.toLong()).coerceAtLeast(0L)
                        dataSize = chunkSize.coerceAtMost(maxAvailable)
                        break
                    }
                    val next = payloadStart.toLong() + chunkSize + (chunkSize and 1L)
                    if (next <= pos || next > Int.MAX_VALUE) break
                    pos = next.toInt()
                }

                if (dataOffset < 0 || dataSize <= 0L) null
                else StreamingWavLayout(sampleRate, dataOffset, dataSize - (dataSize % 2L))
            }
        }.getOrNull()
    }

    private fun streamWavPcmToOutput(wavFile: File, out: OutputStream, buffer: ByteArray): Long {
        val layout = readWavLayout(wavFile) ?: return 0L
        if (layout.dataSize <= 0L) return 0L
        var remaining = layout.dataSize
        var totalWritten = 0L
        FileInputStream(wavFile).use { input ->
            skipFully(input, layout.dataOffset.toLong())
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) break
                out.write(buffer, 0, read)
                totalWritten += read
                remaining -= read
            }
        }
        return totalWritten
    }

    private fun writeSilence(out: OutputStream, totalBytes: Long, zeroBuffer: ByteArray) {
        var remaining = totalBytes
        while (remaining > 0L) {
            val chunk = minOf(zeroBuffer.size.toLong(), remaining).toInt()
            out.write(zeroBuffer, 0, chunk)
            remaining -= chunk
        }
    }

    private fun skipFully(input: FileInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped <= 0L) {
                if (input.read() < 0) break
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private fun patchWavHeader(file: File, totalAudioLen: Long, sampleRate: Int) {
        val totalDataLen = totalAudioLen + 36L
        val byteRate = sampleRate.toLong() * CHANNELS * BYTES_PER_SAMPLE
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen.toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk size
            putShort(1) // PCM format
            putShort(CHANNELS.toShort())
            putInt(sampleRate)
            putInt(byteRate.toInt())
            putShort((CHANNELS * BYTES_PER_SAMPLE).toShort()) // block align
            putShort((BYTES_PER_SAMPLE * 8).toShort()) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalAudioLen.toInt())
        }.array()

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(header)
        }
    }
}
