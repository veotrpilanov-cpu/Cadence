package com.example.parsers

import com.example.data.BookFormat

data class ParsedChapter(
    val title: String,
    val paragraphs: List<String>
)

data class ParsedBook(
    val title: String,
    val author: String,
    val format: BookFormat,
    val chapters: List<ParsedChapter>,
    val fileSizeBytes: Long
)

object TextChunker {
    private const val MAX_CHUNK_CHARS = 480

    fun splitIntoReadableParagraphs(rawBlocks: List<String>): List<String> {
        val result = mutableListOf<String>()
        for (raw in rawBlocks) {
            val cleaned = raw
                .replace(Regex("[ \t]+"), " ")
                .replace(Regex("\\s*\\n\\s*"), " ")
                .trim()
            if (cleaned.isEmpty()) continue
            if (cleaned.length <= MAX_CHUNK_CHARS) {
                result.add(cleaned)
            } else {
                result.addAll(splitLongParagraph(cleaned))
            }
        }
        return result
    }

    private fun splitLongParagraph(text: String): List<String> {
        val sentences = text.split(Regex("(?<=[.!?])\\s+(?=[A-Z\"'“‘])"))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (sentence in sentences) {
            val s = sentence.trim()
            if (s.isEmpty()) continue
            if (current.isEmpty()) {
                current.append(s)
            } else if (current.length + s.length + 1 <= MAX_CHUNK_CHARS) {
                current.append(' ').append(s)
            } else {
                chunks.add(current.toString())
                current.clear()
                current.append(s)
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString())
        }
        // Fallback if a single sentence is huge without punctuation
        return chunks.flatMap { chunk ->
            if (chunk.length <= MAX_CHUNK_CHARS * 2) listOf(chunk)
            else chunk.chunked(MAX_CHUNK_CHARS) { it.toString().trim() }
        }
    }
}
