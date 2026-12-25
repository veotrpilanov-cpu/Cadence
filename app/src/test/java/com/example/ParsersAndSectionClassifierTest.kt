package com.example

import com.example.data.BookFormat
import com.example.parsers.SectionClassifier
import com.example.parsers.SectionType
import com.example.parsers.TextAndMarkdownParser
import com.example.parsers.TextChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParsersAndSectionClassifierTest {

    @Test
    fun markdownParser_extractsTitleChaptersAndStripsSyntax() {
        val md = """
            # The Quiet Harbor

            Opening **warm** line with a [link](https://example.com) and `code`.

            ## Chapter One

            > Remember the lantern by the pier.

            - First wave arrived slowly.
            - ![ignored](cover.png)

            ```
            val ignored = true
            ```

            ## Chapter Two

            *Morning* returned over the water.
        """.trimIndent()

        val parsed = TextAndMarkdownParser.parse(md, "fallback", isMarkdown = true, fileSizeBytes = md.length.toLong())
        assertEquals("The Quiet Harbor", parsed.title)
        assertEquals(BookFormat.MD, parsed.format)
        assertEquals(3, parsed.chapters.size)
        assertEquals("Chapter One", parsed.chapters[1].title)

        val ch1Text = parsed.chapters[1].paragraphs.joinToString(" ")
        assertFalse(ch1Text.contains("ignored"))
        assertFalse(ch1Text.contains("!["))
        assertTrue(ch1Text.contains("Remember the lantern"))
        assertTrue(ch1Text.contains("First wave arrived slowly."))

        val opening = parsed.chapters[0].paragraphs.joinToString(" ")
        assertTrue(opening.contains("warm"))
        assertTrue(opening.contains("link"))
        assertFalse(opening.contains("**"))
        assertFalse(opening.contains("https://example.com"))
    }

    @Test
    fun plainTextParser_detectsChapterHeadings() {
        val txt = """
            Prologue: Before the Fog

            The town slept beside the dark breakwater.

            Chapter 1: The Signal

            At dawn a red flare rose above the lighthouse.

            Chapter 2: The Return

            Every boat came home before noon.
        """.trimIndent()

        val parsed = TextAndMarkdownParser.parse(txt, "Signal", isMarkdown = false, fileSizeBytes = 200L)
        assertEquals(BookFormat.TXT, parsed.format)
        assertEquals(3, parsed.chapters.size)
        assertEquals("Chapter 1: The Signal", parsed.chapters[1].title)
        assertEquals("Chapter 2: The Return", parsed.chapters[2].title)
    }

    @Test(expected = IllegalArgumentException::class)
    fun plainTextParser_rejectsBlankInput() {
        TextAndMarkdownParser.parse("   \n\n  ", "Empty", isMarkdown = false, fileSizeBytes = 0L)
    }

    @Test
    fun textChunker_splitsLongParagraphsOnSentenceBoundaries() {
        val sentences = (1..12).map {
            "Sentence number $it describes the calm sea drifting gently past the old wooden dock in the morning light."
        }
        val combined = sentences.joinToString(" ")
        val chunks = TextChunker.splitIntoReadableParagraphs(listOf(combined))
        assertTrue("Expected multiple chunks for long text", chunks.size >= 3)
        chunks.forEach { chunk ->
            assertTrue("Chunk should stay reasonably sized: ${chunk.length}", chunk.length <= 520)
            assertTrue(chunk.isNotBlank())
        }
    }

    @Test
    fun sectionClassifier_skipsTocCopyrightCoverIndexAndBackMatter() {
        val toc = SectionClassifier.classify(
            title = "Table of Contents",
            paragraphs = listOf("Chapter 1 ... 1", "Chapter 2 ... 14"),
            chapterIndex = 1,
            totalChapters = 10
        )
        assertEquals(SectionType.TOC, toc.type)
        assertTrue(toc.shouldSkipByDefault)

        val tocByBody = SectionClassifier.classify(
            title = "Overview",
            paragraphs = listOf(
                "Contents",
                "Chapter 1",
                "Chapter 2",
                "Chapter 3",
                "Chapter 4"
            ),
            chapterIndex = 1,
            totalChapters = 10
        )
        assertEquals(SectionType.TOC, tocByBody.type)
        assertTrue(tocByBody.shouldSkipByDefault)

        val copyright = SectionClassifier.classify(
            title = "Legal Notice",
            paragraphs = listOf("Copyright 2025 © Example Press. All rights reserved. ISBN 978-0-00-000000-0."),
            chapterIndex = 1,
            totalChapters = 10
        )
        assertEquals(SectionType.COPYRIGHT, copyright.type)
        assertTrue(copyright.shouldSkipByDefault)

        val cover = SectionClassifier.classify(
            title = "Intro",
            paragraphs = listOf("The Lantern Keeper"),
            chapterIndex = 0,
            totalChapters = 10
        )
        assertEquals(SectionType.COVER, cover.type)
        assertTrue(cover.shouldSkipByDefault)

        val index = SectionClassifier.classify(
            title = "Index",
            paragraphs = listOf("Anchors, 12", "Beacons, 44"),
            chapterIndex = 9,
            totalChapters = 10
        )
        assertEquals(SectionType.INDEX, index.type)
        assertTrue(index.shouldSkipByDefault)

        val backMatter = SectionClassifier.classify(
            title = "About the Author",
            paragraphs = listOf("She lives by the coast and writes novels."),
            chapterIndex = 9,
            totalChapters = 10
        )
        assertEquals(SectionType.BACK_MATTER, backMatter.type)
        assertTrue(backMatter.shouldSkipByDefault)
    }

    @Test
    fun sectionClassifier_keepsNormalNarrativeChaptersPlayable() {
        val story = SectionClassifier.classify(
            title = "Chapter 1: The Arrival",
            paragraphs = listOf(
                "The ferry groaned against the timber pilings as mist drifted across the bay. Elena pulled her coat tighter and stepped onto the wet planks, clutching the letter that had arrived three mornings earlier.",
                "No one had met her at the dock, which suited her well enough after the long journey north."
            ),
            chapterIndex = 2,
            totalChapters = 10
        )
        assertEquals(SectionType.CONTENT, story.type)
        assertFalse(story.shouldSkipByDefault)
    }

    @Test
    fun bookFormat_detectsFromExtensionAndMime() {
        assertEquals(BookFormat.EPUB, BookFormat.fromExtensionOrMime("novel.EPUB", null))
        assertEquals(BookFormat.PDF, BookFormat.fromExtensionOrMime("paper.bin", "application/pdf"))
        assertEquals(BookFormat.MD, BookFormat.fromExtensionOrMime("notes.markdown", null))
        assertEquals(BookFormat.TXT, BookFormat.fromExtensionOrMime("story.txt", "text/plain"))
    }
}
