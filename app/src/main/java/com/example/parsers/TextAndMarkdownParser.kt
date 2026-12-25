package com.example.parsers

import com.example.data.BookFormat

object TextAndMarkdownParser {

    fun parse(
        rawText: String,
        fallbackTitle: String,
        isMarkdown: Boolean,
        fileSizeBytes: Long
    ): ParsedBook {
        val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        require(normalized.isNotBlank()) { "The selected document contains no readable text." }

        val chapters = if (isMarkdown) {
            parseMarkdownChapters(normalized, fallbackTitle)
        } else {
            parsePlainTextChapters(normalized, fallbackTitle)
        }

        val cleanedChapters = chapters.filter { it.paragraphs.isNotEmpty() }
        require(cleanedChapters.isNotEmpty()) { "Could not extract readable paragraphs from this file." }

        val detectedTitle = if (isMarkdown) {
            extractMarkdownTitle(normalized) ?: fallbackTitle
        } else {
            fallbackTitle
        }

        return ParsedBook(
            title = detectedTitle,
            author = if (isMarkdown) "Markdown Document" else "Local Text",
            format = if (isMarkdown) BookFormat.MD else BookFormat.TXT,
            chapters = cleanedChapters,
            fileSizeBytes = fileSizeBytes
        )
    }

    private fun extractMarkdownTitle(text: String): String? {
        val line = text.lineSequence().firstOrNull { it.trimStart().startsWith("# ") }
        return line?.removePrefix("#")?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun parseMarkdownChapters(text: String, fallbackTitle: String): List<ParsedChapter> {
        val headingRegex = Regex("^(#{1,2})\\s+(.+)$")
        val chapters = mutableListOf<ParsedChapter>()
        var currentTitle = fallbackTitle
        val buffer = mutableListOf<String>()

        fun flush() {
            val rawBlocks = buffer.joinToString("\n").split(Regex("\\n\\s*\\n+"))
                .map { stripMarkdownSyntax(it) }
                .filter { it.isNotBlank() }
            val paragraphs = TextChunker.splitIntoReadableParagraphs(rawBlocks)
            if (paragraphs.isNotEmpty()) {
                chapters.add(ParsedChapter(currentTitle, paragraphs))
            }
            buffer.clear()
        }

        for (line in text.lines()) {
            val match = headingRegex.matchEntire(line.trim())
            if (match != null) {
                flush()
                currentTitle = stripMarkdownSyntax(match.groupValues[2]).ifBlank { currentTitle }
            } else {
                buffer.add(line)
            }
        }
        flush()
        return chapters
    }

    private fun parsePlainTextChapters(text: String, fallbackTitle: String): List<ParsedChapter> {
        val chapterLineRegex = Regex(
            "^(chapter|part|book|prologue|epilogue|section)\\s+([ivxlcdm]+|\\d+)[:.\\-\\s]*(.*)$",
            RegexOption.IGNORE_CASE
        )
        val chapters = mutableListOf<ParsedChapter>()
        var currentTitle = "Opening"
        var sawHeading = false
        val buffer = mutableListOf<String>()

        fun flush() {
            val rawBlocks = buffer.joinToString("\n").split(Regex("\\n\\s*\\n+"))
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val paragraphs = TextChunker.splitIntoReadableParagraphs(rawBlocks)
            if (paragraphs.isNotEmpty()) {
                chapters.add(ParsedChapter(currentTitle, paragraphs))
            }
            buffer.clear()
        }

        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.length in 5..80 && chapterLineRegex.matches(trimmed)) {
                flush()
                sawHeading = true
                currentTitle = trimmed
            } else {
                buffer.add(line)
            }
        }
        flush()

        if (!sawHeading && chapters.size == 1) {
            return listOf(chapters.first().copy(title = fallbackTitle))
        }
        return chapters
    }

    private fun stripMarkdownSyntax(block: String): String {
        return block
            .replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "") // images
            .replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1") // links
            .replace(Regex("```[\\s\\S]*?```"), "") // fenced code blocks
            .replace(Regex("`([^`]+)`"), "$1") // inline code
            .replace(Regex("(?m)^#{1,6}\\s+"), "") // sub-headings
            .replace(Regex("(?m)^>\\s?"), "") // blockquotes
            .replace(Regex("(?m)^[-*+]\\s+"), "") // bullet markers
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1") // bold
            .replace(Regex("__([^_]+)__"), "$1")
            .replace(Regex("\\*([^*]+)\\*"), "$1") // italic
            .replace(Regex("_([^_]+)_"), "$1")
            .replace(Regex("(?m)^(-{3,}|\\*{3,})$"), "") // horizontal rules
            .trim()
    }
}
