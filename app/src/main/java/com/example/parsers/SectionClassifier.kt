package com.example.parsers

enum class SectionType(val label: String, val autoSkipDefault: Boolean) {
    CONTENT("Chapter", false),
    TOC("Table of Contents", true),
    COPYRIGHT("Copyright", true),
    COVER("Cover", true),
    INDEX("Index", true),
    FRONT_MATTER("Front Matter", true),
    BACK_MATTER("Back Matter", true)
}

data class ClassifiedSection(
    val type: SectionType,
    val shouldSkipByDefault: Boolean
)

/**
 * Identifies front/back matter sections (ToC, Copyright, Cover, Index, etc.)
 * so both narration playback and batch audio generation can skip them automatically.
 */
object SectionClassifier {

    private val tocTitlePatterns = listOf(
        Regex("^\\s*(table of contents|contents|toc|chapter list|index of chapters)\\s*$", RegexOption.IGNORE_CASE),
        Regex("^\\s*list of (illustrations|figures|tables|maps)\\s*$", RegexOption.IGNORE_CASE)
    )

    private val copyrightTitlePatterns = listOf(
        Regex("copyright|title\\s*page|imprint|colophon|publication|license|all rights reserved", RegexOption.IGNORE_CASE)
    )

    private val coverTitlePatterns = listOf(
        Regex("^\\s*(cover|front cover|back cover|half title|half-title|book cover|jacket)\\s*$", RegexOption.IGNORE_CASE)
    )

    private val indexTitlePatterns = listOf(
        Regex("^\\s*(index|alphabetical index|subject index|name index|bibliography|references|works cited|notes|endnotes|glossary)\\s*$", RegexOption.IGNORE_CASE)
    )

    private val frontMatterPatterns = listOf(
        Regex("^\\s*(dedication|epigraph|also by|other books by|praise for|advance praise)\\s*$", RegexOption.IGNORE_CASE)
    )

    private val backMatterPatterns = listOf(
        Regex("^\\s*(about the author|acknowledgments|acknowledgements|author's note|colophon|advertisements|excerpt from|preview of)\\s*$", RegexOption.IGNORE_CASE)
    )

    fun classify(title: String, paragraphs: List<String>, chapterIndex: Int, totalChapters: Int): ClassifiedSection {
        val cleanTitle = title.trim()

        if (tocTitlePatterns.any { it.containsMatchIn(cleanTitle) } || looksLikeTocBody(paragraphs)) {
            return ClassifiedSection(SectionType.TOC, true)
        }
        if (copyrightTitlePatterns.any { it.containsMatchIn(cleanTitle) } || looksLikeCopyrightBody(paragraphs, chapterIndex)) {
            return ClassifiedSection(SectionType.COPYRIGHT, true)
        }
        if (coverTitlePatterns.any { it.containsMatchIn(cleanTitle) } ||
            (chapterIndex == 0 && paragraphs.size <= 2 && paragraphs.sumOf { it.length } < 80)
        ) {
            return ClassifiedSection(SectionType.COVER, true)
        }
        if (indexTitlePatterns.any { it.containsMatchIn(cleanTitle) }) {
            return ClassifiedSection(SectionType.INDEX, true)
        }
        if (chapterIndex <= 3 && frontMatterPatterns.any { it.containsMatchIn(cleanTitle) }) {
            return ClassifiedSection(SectionType.FRONT_MATTER, true)
        }
        if (chapterIndex >= (totalChapters - 4).coerceAtLeast(1) && backMatterPatterns.any { it.containsMatchIn(cleanTitle) }) {
            return ClassifiedSection(SectionType.BACK_MATTER, true)
        }

        return ClassifiedSection(SectionType.CONTENT, false)
    }

    private fun looksLikeTocBody(paragraphs: List<String>): Boolean {
        if (paragraphs.isEmpty() || paragraphs.size > 40) return false
        val joined = paragraphs.joinToString("\n").lowercase()
        val hasTocPhrase = joined.contains("table of contents") ||
            (paragraphs.firstOrNull()?.trim()?.equals("contents", ignoreCase = true) == true)

        val chapterRefs = Regex("\\b(chapter|part|book|section)\\s+([ivxlcdm]+|\\d+)\\b", RegexOption.IGNORE_CASE)
            .findAll(joined).count()
        val shortEntryCount = paragraphs.count { it.length in 3..55 && !it.endsWith(".") }
        val shortRatio = shortEntryCount.toFloat() / paragraphs.size.toFloat()
        val dottedLeaderCount = paragraphs.count { Regex("\\.{3,}|\\s\\d{1,4}$").containsMatchIn(it) }

        return (hasTocPhrase && (chapterRefs >= 2 || shortRatio >= 0.5f)) ||
            (chapterRefs >= 4 && shortRatio >= 0.6f) ||
            (dottedLeaderCount >= 3 && shortRatio >= 0.5f)
    }

    private fun looksLikeCopyrightBody(paragraphs: List<String>, chapterIndex: Int): Boolean {
        if (chapterIndex > 3 || paragraphs.isEmpty()) return false
        val sample = paragraphs.take(10).joinToString(" ").lowercase()
        var signals = 0
        if (sample.contains("copyright") || sample.contains("©")) signals += 2
        if (sample.contains("isbn")) signals += 2
        if (sample.contains("all rights reserved")) signals += 2
        if (sample.contains("published by") || sample.contains("first edition")) signals += 1
        if (sample.contains("library of congress")) signals += 2
        if (sample.contains("project gutenberg")) signals += 1
        return signals >= 3
    }
}
