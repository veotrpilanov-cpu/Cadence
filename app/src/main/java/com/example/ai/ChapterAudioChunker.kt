package com.example.ai

import com.example.data.ProsodySegmentEntity

/**
 * Option 1: Groups consecutive chapter paragraphs into ~1.5–2.5 minute multi-paragraph blocks so
 * whole-chapter audio generation makes 5–10x fewer TTS API calls while maintaining consistent tone
 * and accurate per-paragraph seek/highlight timings inside the stored M4A track.
 */
object ChapterAudioChunker {
    const val DEFAULT_TARGET_MAX_CHARS = 2_000
    const val DEFAULT_HARD_MAX_CHARS = 2_600

    data class AudioChunk(
        val chunkIndex: Int,
        val paragraphIndices: List<Int>,
        val paragraphs: List<String>,
        val prosodies: List<ProsodySegmentEntity>,
        val combinedRawText: String,
        val combinedScript: String,
        val dominantProsody: ProsodySegmentEntity,
        val pauseAfterChunkMs: Int
    )

    fun buildChunks(
        bookId: Long,
        chapterIndex: Int,
        paragraphs: List<String>,
        prosodiesByParagraph: Map<Int, ProsodySegmentEntity>,
        enabledTones: Set<String>,
        targetMaxChars: Int = DEFAULT_TARGET_MAX_CHARS,
        hardMaxChars: Int = DEFAULT_HARD_MAX_CHARS
    ): List<AudioChunk> {
        if (paragraphs.isEmpty()) return emptyList()
        val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
        val chunks = mutableListOf<AudioChunk>()

        val currentIndices = mutableListOf<Int>()
        val currentTexts = mutableListOf<String>()
        val currentProsodies = mutableListOf<ProsodySegmentEntity>()
        var currentChars = 0

        fun flushChunk() {
            if (currentTexts.isEmpty()) return
            val combinedRaw = currentTexts.joinToString("\n\n")
            val combinedScript = currentProsodies.mapIndexed { idx, p ->
                val cleaned = p.taggedScript.trim().ifBlank { currentTexts[idx] }
                TonePolicy.stripDisallowedCues(cleaned, allowedTones)
            }.joinToString("\n\n")

            // Weight dominant emotion by character count so a 2-word heading never overrides prose.
            val weightByEmotion = mutableMapOf<String, Int>()
            for (i in currentProsodies.indices) {
                val emo = currentProsodies[i].emotion
                weightByEmotion[emo] = (weightByEmotion[emo] ?: 0) + currentTexts[i].length.coerceAtLeast(1)
            }
            val dominantEmotion = weightByEmotion.maxByOrNull { it.value }?.key
                ?: currentProsodies.first().emotion
            val anchor = currentProsodies.firstOrNull { it.emotion == dominantEmotion }
                ?: currentProsodies.first()
            val avgIntensity = currentProsodies.map { it.intensity }.average().toFloat()
            val avgRate = currentProsodies.map { it.rateMultiplier }.average().toFloat()
            val avgPitch = currentProsodies.map { it.pitchOffset }.average().toFloat()
            val dominant = TonePolicy.sanitizeProsody(
                anchor.copy(
                    emotion = dominantEmotion,
                    intensity = avgIntensity,
                    rateMultiplier = avgRate,
                    pitchOffset = avgPitch,
                    taggedScript = combinedScript,
                    deliveryNote = TonePolicy.deliveryNoteForTone(dominantEmotion)
                ),
                allowedTones
            )

            chunks.add(
                AudioChunk(
                    chunkIndex = chunks.size,
                    paragraphIndices = currentIndices.toList(),
                    paragraphs = currentTexts.toList(),
                    prosodies = currentProsodies.toList(),
                    combinedRawText = combinedRaw,
                    combinedScript = combinedScript,
                    dominantProsody = dominant,
                    pauseAfterChunkMs = currentProsodies.last().pauseAfterMs.coerceIn(220, 950)
                )
            )
            currentIndices.clear()
            currentTexts.clear()
            currentProsodies.clear()
            currentChars = 0
        }

        for ((pIdx, raw) in paragraphs.withIndex()) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val prosody = TonePolicy.sanitizeProsody(
                prosodiesByParagraph[pIdx] ?: HeuristicProsodyAnalyzer.analyze(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    paragraphIndex = pIdx,
                    text = clean,
                    enabledTones = allowedTones
                ),
                allowedTones
            )

            val nextChars = if (currentChars == 0) clean.length else currentChars + 2 + clean.length
            val exceedsTarget = currentTexts.isNotEmpty() && nextChars > targetMaxChars
            val isHugeSingle = clean.length > hardMaxChars
            if (exceedsTarget || (isHugeSingle && currentTexts.isNotEmpty())) {
                flushChunk()
            }

            currentIndices.add(pIdx)
            currentTexts.add(clean)
            currentProsodies.add(prosody)
            currentChars = if (currentChars == 0) clean.length else currentChars + 2 + clean.length

            if (isHugeSingle) {
                flushChunk()
            }
        }
        flushChunk()
        return chunks
    }

    /**
     * Distributes an audio chunk's measured duration proportionally across its member paragraphs
     * so chapter-level playback highlights and paragraph seeking remain smoothly aligned.
     */
    fun estimateParagraphTimings(
        chunk: AudioChunk,
        chunkStartMs: Long,
        chunkDurationMs: Long
    ): List<ParagraphAudioTiming> {
        if (chunk.paragraphIndices.isEmpty()) return emptyList()
        val safeDuration = chunkDurationMs.coerceAtLeast(1L)
        if (chunk.paragraphIndices.size == 1) {
            return listOf(
                ParagraphAudioTiming(
                    paragraphIndex = chunk.paragraphIndices.first(),
                    startMs = chunkStartMs,
                    endMs = chunkStartMs + safeDuration
                )
            )
        }

        val weights = chunk.paragraphs.mapIndexed { idx, text ->
            val sentencePauses = text.count { it == '.' || it == '!' || it == '?' } * 6
            val softPauses = text.count { it == ',' || it == ';' || it == ':' } * 2
            val trailingPause = if (idx < chunk.paragraphs.lastIndex) {
                (chunk.prosodies.getOrNull(idx)?.pauseAfterMs ?: 400) / 25
            } else {
                0
            }
            (text.length + sentencePauses + softPauses + trailingPause).coerceAtLeast(8).toDouble()
        }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        val timings = mutableListOf<ParagraphAudioTiming>()
        var cursorMs = chunkStartMs
        val chunkEndMs = chunkStartMs + safeDuration

        for (i in chunk.paragraphIndices.indices) {
            val isLast = i == chunk.paragraphIndices.lastIndex
            val endMs = if (isLast) {
                chunkEndMs
            } else {
                val slice = ((weights[i] / totalWeight) * safeDuration).toLong().coerceAtLeast(1L)
                (cursorMs + slice).coerceAtMost(chunkEndMs)
            }
            timings.add(
                ParagraphAudioTiming(
                    paragraphIndex = chunk.paragraphIndices[i],
                    startMs = cursorMs,
                    endMs = endMs.coerceAtLeast(cursorMs)
                )
            )
            cursorMs = endMs
        }
        return timings
    }
}
