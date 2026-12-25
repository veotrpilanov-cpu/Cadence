package com.example.ai

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "ChapterAudioEncoder"

/**
 * Pure metadata parsed from a mono/stereo 16-bit PCM WAV header.
 */
data class WavDataLayout(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataSize: Int
)

/**
 * Compresses stitched PCM WAV chapter tracks into compact M4A (AAC-LC) files using
 * Android's built-in MediaCodec + MediaMuxer with zero extra dependencies.
 * Falls back cleanly by returning null if encoding is unavailable on the device.
 */
object ChapterAudioEncoder {

    private const val AAC_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
    private const val TARGET_BITRATE = 48_000 // Crisp mono speech at ~0.36 MB/min (vs ~2.9 MB/min WAV)
    private const val DEQUEUE_TIMEOUT_FEED_US = 2_000L
    private const val DEQUEUE_TIMEOUT_DRAIN_US = 10_000L

    /**
     * Streams per-paragraph WAV parts and silence gaps directly into a single M4A (AAC-LC) track
     * with zero intermediate stitched WAV file on disk, returning exact paragraph timings.
     */
    fun encodeWavPartsToM4a(
        parts: List<ChapterTrackStitcher.WavPart>,
        outputM4a: File,
        bitrate: Int = TARGET_BITRATE
    ): StitchedChapterTrack? {
        val validParts = parts.filter { it.file.exists() && it.file.length() > 44L }
        if (validParts.isEmpty()) return null
        val firstLayout = parseWavLayout(validParts.first().file) ?: return null
        val sampleRate = firstLayout.sampleRate
        val channels = firstLayout.channels
        val bytesPerFrame = channels * (firstLayout.bitsPerSample / 8)
        if (bytesPerFrame <= 0) return null

        val tempFile = File(outputM4a.parentFile, "${outputM4a.name}.tmp")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            outputM4a.parentFile?.mkdirs()
            if (tempFile.exists()) tempFile.delete()

            val format = MediaFormat.createAudioFormat(AAC_MIME, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }

            codec = MediaCodec.createEncoderByType(AAC_MIME).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var inputDone = false
            var outputDone = false
            var totalFramesFed = 0L
            val timings = mutableListOf<ParagraphAudioTiming>()

            val readBuffer = ByteArray(16 * 1024 - ((16 * 1024) % bytesPerFrame))
            val silenceBuffer = ByteArray(8 * 1024 - ((8 * 1024) % bytesPerFrame))

            var partIdx = 0
            var activeStream: java.io.FileInputStream? = null
            var activeRemainingBytes = 0
            var activeStartMs = 0L
            var pendingSilenceBytes = 0
            var activePartParagraphIndex = -1

            fun closeActiveStream() {
                runCatching { activeStream?.close() }
                activeStream = null
                activeRemainingBytes = 0
            }

            fun openNextPartIfNeeded(): Boolean {
                if (activeStream != null || pendingSilenceBytes > 0) return true
                while (partIdx < validParts.size) {
                    val part = validParts[partIdx]
                    val layout = parseWavLayout(part.file)
                    if (layout == null || layout.dataSize <= 0) {
                        partIdx++
                        continue
                    }
                    val stream = part.file.inputStream()
                    var skipped = 0L
                    while (skipped < layout.dataOffset) {
                        val s = stream.skip(layout.dataOffset - skipped)
                        if (s <= 0L) break
                        skipped += s
                    }
                    activeStream = stream
                    activeRemainingBytes = layout.dataSize - (layout.dataSize % bytesPerFrame)
                    activePartParagraphIndex = part.paragraphIndex
                    activeStartMs = (totalFramesFed * 1_000L) / sampleRate
                    return true
                }
                return false
            }

            fun drainCodecOutput(timeoutUs: Long) {
                while (true) {
                    val outIdx = codec!!.dequeueOutputBuffer(bufferInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) {
                                throw IllegalStateException("MediaCodec output format changed twice.")
                            }
                            trackIndex = muxer!!.addTrack(codec!!.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec!!.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer!!.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                            codec!!.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                                return
                            }
                            if (!inputDone) continue
                        }
                        else -> return
                    }
                }
            }

            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_FEED_US)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                var queued = false
                                while (!queued) {
                                    if (!openNextPartIfNeeded()) {
                                        val eosPtsUs = (totalFramesFed * 1_000_000L) / sampleRate
                                        codec.queueInputBuffer(
                                            inIdx,
                                            0,
                                            0,
                                            eosPtsUs,
                                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                        )
                                        inputDone = true
                                        queued = true
                                    } else if (activeStream != null) {
                                        val maxToRead = minOf(readBuffer.size, inBuf.capacity(), activeRemainingBytes)
                                        val read = if (maxToRead > 0) activeStream!!.read(readBuffer, 0, maxToRead) else -1
                                        if (read <= 0) {
                                            val endMs = (totalFramesFed * 1_000L) / sampleRate
                                            if (activePartParagraphIndex >= 0) {
                                                timings.add(
                                                    ParagraphAudioTiming(
                                                        paragraphIndex = activePartParagraphIndex,
                                                        startMs = activeStartMs,
                                                        endMs = endMs
                                                    )
                                                )
                                            }
                                            closeActiveStream()
                                            val currentPart = validParts[partIdx]
                                            val pauseMs = currentPart.pauseAfterMs.coerceIn(150, 1200)
                                            if (partIdx < validParts.lastIndex && pauseMs > 0) {
                                                val silenceFrames = (pauseMs.toLong() * sampleRate) / 1_000L
                                                pendingSilenceBytes = (silenceFrames * bytesPerFrame).toInt()
                                            }
                                            partIdx++
                                            // Continue loop to fill this exact input buffer with silence or the next part.
                                        } else {
                                            val aligned = read - (read % bytesPerFrame)
                                            if (aligned > 0) {
                                                inBuf.put(readBuffer, 0, aligned)
                                                val ptsUs = (totalFramesFed * 1_000_000L) / sampleRate
                                                totalFramesFed += aligned / bytesPerFrame
                                                activeRemainingBytes -= aligned
                                                codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                                                queued = true
                                            } else {
                                                activeRemainingBytes = 0
                                            }
                                        }
                                    } else if (pendingSilenceBytes > 0) {
                                        val chunkBytes = minOf(silenceBuffer.size, inBuf.capacity(), pendingSilenceBytes)
                                        val aligned = chunkBytes - (chunkBytes % bytesPerFrame)
                                        if (aligned > 0) {
                                            inBuf.put(silenceBuffer, 0, aligned)
                                            val ptsUs = (totalFramesFed * 1_000_000L) / sampleRate
                                            totalFramesFed += aligned / bytesPerFrame
                                            pendingSilenceBytes -= aligned
                                            codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                                            queued = true
                                        } else {
                                            pendingSilenceBytes = 0
                                        }
                                    }
                                }
                            }
                        }
                    }
                    drainCodecOutput(if (inputDone) DEQUEUE_TIMEOUT_DRAIN_US else 0L)
                }
            } finally {
                closeActiveStream()
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null
            codec.stop()
            codec.release()
            codec = null

            if (totalFramesFed > 0L && timings.isNotEmpty() && tempFile.exists() && tempFile.length() > 100L) {
                if (outputM4a.exists()) outputM4a.delete()
                val committed = if (tempFile.renameTo(outputM4a)) {
                    outputM4a
                } else {
                    tempFile.copyTo(outputM4a, overwrite = true)
                    tempFile.delete()
                    outputM4a
                }
                val totalDurationMs = (totalFramesFed * 1_000L) / sampleRate
                Log.i(TAG, "Direct-encoded ${timings.size} parts -> ${committed.length()}B M4A (${totalDurationMs}ms)")
                StitchedChapterTrack(
                    outputFile = committed,
                    totalDurationMs = totalDurationMs,
                    sizeBytes = committed.length(),
                    timings = timings
                )
            } else {
                tempFile.delete()
                null
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Direct AAC encoding unavailable; will fall back to stitched WAV", e)
            runCatching { tempFile.delete() }
            null
        } finally {
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    fun parseWavLayout(wavFile: File): WavDataLayout? {
        if (!wavFile.exists() || wavFile.length() <= 44L) return null
        return runCatching {
            val headerBytes = wavFile.inputStream().use { input ->
                val buf = ByteArray(wavFile.length().coerceAtMost(4096L).toInt())
                val read = input.read(buf)
                if (read <= 44) return@use null
                buf.copyOf(read)
            } ?: return null

            parseWavLayout(headerBytes, wavFile.length().toInt())
        }.getOrNull()
    }

    fun parseWavLayout(header: ByteArray, totalFileLength: Int = header.size): WavDataLayout? {
        if (header.size < 44) return null
        val isRiff = header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte()
        if (!isRiff) return null

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var sampleRate = 24_000
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = -1

        while (pos + 8 <= header.size) {
            val id = String(header, pos, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 0) break
            val payloadStart = pos + 8
            if (id == "fmt " && payloadStart + 16 <= header.size) {
                channels = buf.getShort(payloadStart + 2).toInt().coerceIn(1, 2)
                sampleRate = buf.getInt(payloadStart + 4).takeIf { it in 8000..96000 } ?: 24_000
                bitsPerSample = buf.getShort(payloadStart + 14).toInt().takeIf { it == 16 } ?: 16
            } else if (id == "data") {
                dataOffset = payloadStart
                dataSize = chunkSize.coerceAtMost((totalFileLength - payloadStart).coerceAtLeast(0))
                break
            }
            pos = payloadStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0) return null
        return WavDataLayout(
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            dataOffset = dataOffset,
            dataSize = dataSize - (dataSize % (channels * (bitsPerSample / 8)))
        )
    }

    /**
     * Encodes [wavFile] (16-bit PCM WAV) into [outputM4a] (AAC-LC in MP4 container).
     * Returns [outputM4a] on success, or null on failure (cleaning up any partial output file).
     */
    fun encodeWavToM4a(wavFile: File, outputM4a: File, bitrate: Int = TARGET_BITRATE): File? {
        val layout = parseWavLayout(wavFile) ?: return null
        val bytesPerSampleFrame = layout.channels * (layout.bitsPerSample / 8)
        if (bytesPerSampleFrame <= 0) return null

        val tempFile = File(outputM4a.parentFile, "${outputM4a.name}.tmp")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            outputM4a.parentFile?.mkdirs()
            if (tempFile.exists()) tempFile.delete()

            val format = MediaFormat.createAudioFormat(AAC_MIME, layout.sampleRate, layout.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }

            codec = MediaCodec.createEncoderByType(AAC_MIME).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var inputDone = false
            var outputDone = false
            var totalFramesFed = 0L
            var remainingBytes = layout.dataSize
            val readBuffer = ByteArray(8192 - (8192 % bytesPerSampleFrame))

            wavFile.inputStream().use { input ->
                var skipped = 0L
                while (skipped < layout.dataOffset) {
                    val s = input.skip(layout.dataOffset - skipped)
                    if (s <= 0L) break
                    skipped += s
                }

                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_FEED_US)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val maxToRead = minOf(readBuffer.size, inBuf.capacity(), remainingBytes)
                                val read = if (maxToRead > 0) input.read(readBuffer, 0, maxToRead) else -1
                                if (read <= 0) {
                                    val eosPtsUs = (totalFramesFed * 1_000_000L) / layout.sampleRate
                                    codec.queueInputBuffer(
                                        inIdx,
                                        0,
                                        0,
                                        eosPtsUs,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val aligned = read - (read % bytesPerSampleFrame)
                                    inBuf.put(readBuffer, 0, aligned)
                                    val ptsUs = (totalFramesFed * 1_000_000L) / layout.sampleRate
                                    totalFramesFed += aligned / bytesPerSampleFrame
                                    remainingBytes -= aligned
                                    codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(
                        bufferInfo,
                        if (inputDone) DEQUEUE_TIMEOUT_DRAIN_US else 0L
                    )
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            // Keep draining until EOS arrives.
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) {
                                throw IllegalStateException("MediaCodec output format changed twice.")
                            }
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null
            codec.stop()
            codec.release()
            codec = null

            if (tempFile.exists() && tempFile.length() > 100L) {
                if (outputM4a.exists()) outputM4a.delete()
                if (tempFile.renameTo(outputM4a)) {
                    Log.i(TAG, "Compressed ${wavFile.length()}B WAV -> ${outputM4a.length()}B M4A")
                    outputM4a
                } else {
                    tempFile.copyTo(outputM4a, overwrite = true)
                    tempFile.delete()
                    outputM4a
                }
            } else {
                tempFile.delete()
                null
            }
        } catch (e: Throwable) {
            Log.w(TAG, "AAC encoding unavailable; keeping stitched WAV track", e)
            runCatching { tempFile.delete() }
            null
        } finally {
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }
}
