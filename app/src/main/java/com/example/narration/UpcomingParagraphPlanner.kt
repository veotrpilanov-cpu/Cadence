package com.example.narration

import com.example.data.ChapterEntity

data class UpcomingParagraph(
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val text: String
)

/**
 * Computes a continuous rolling look-ahead queue of upcoming paragraphs across chapter boundaries
 * (skipping marked front/back matter) so short lines like 2-word headings never stall playback.
 */
object UpcomingParagraphPlanner {
    const val DEFAULT_MIN_PARAGRAPHS = 5
    const val DEFAULT_MAX_PARAGRAPHS = 12
    const val DEFAULT_MIN_CHARS = 1_800

    fun collectTargets(
        chapters: List<ChapterEntity>,
        startChapterIndex: Int,
        startParagraphIndex: Int,
        minParagraphs: Int = DEFAULT_MIN_PARAGRAPHS,
        maxParagraphs: Int = DEFAULT_MAX_PARAGRAPHS,
        minChars: Int = DEFAULT_MIN_CHARS
    ): List<UpcomingParagraph> {
        if (chapters.isEmpty() || maxParagraphs <= 0) return emptyList()

        val targets = mutableListOf<UpcomingParagraph>()
        var accumulatedChars = 0
        var chIdx = startChapterIndex
        var pIdx = startParagraphIndex

        while (chIdx in chapters.indices && targets.size < maxParagraphs) {
            val chapter = chapters[chIdx]
            if (chIdx != startChapterIndex && chapter.isSkipped) {
                chIdx++
                pIdx = 0
                continue
            }
            val paragraphs = chapter.paragraphs()
            if (paragraphs.isEmpty()) {
                chIdx++
                pIdx = 0
                continue
            }

            while (pIdx in paragraphs.indices && targets.size < maxParagraphs) {
                val text = paragraphs[pIdx].trim()
                if (text.isNotEmpty()) {
                    targets.add(UpcomingParagraph(chIdx, pIdx, text))
                    accumulatedChars += text.length
                    if (targets.size >= minParagraphs && accumulatedChars >= minChars) {
                        return targets
                    }
                }
                pIdx++
            }
            chIdx++
            pIdx = 0
        }

        return targets
    }
}
