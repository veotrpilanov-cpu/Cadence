package com.example.parsers

import android.content.Context
import com.example.data.BookFormat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.InputStream

object PdfParser {
    @Volatile
    private var initialized = false

    private fun ensureInit(context: Context) {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    PDFBoxResourceLoader.init(context.applicationContext)
                    initialized = true
                }
            }
        }
    }

    fun parse(
        context: Context,
        inputStream: InputStream,
        fallbackTitle: String,
        fileSizeBytes: Long
    ): ParsedBook {
        ensureInit(context)

        val document = try {
            PDDocument.load(inputStream)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "Could not open this PDF. It may be password-protected or corrupted.",
                e
            )
        }

        document.use { doc ->
            if (doc.isEncrypted) {
                throw IllegalArgumentException(
                    "This PDF is password-protected. Please unlock it before importing."
                )
            }

            val pageCount = doc.numberOfPages
            require(pageCount > 0) { "This PDF has no readable pages." }

            val metaTitle = doc.documentInformation?.title?.trim()?.takeIf { it.isNotBlank() }
            val metaAuthor = doc.documentInformation?.author?.trim()?.takeIf { it.isNotBlank() }

            val stripper = PDFTextStripper().apply {
                sortByPosition = true
                paragraphStart = "\n\n"
                lineSeparator = "\n"
            }

            val chapters = mutableListOf<ParsedChapter>()
            val pagesPerSection = when {
                pageCount <= 8 -> pageCount
                pageCount <= 40 -> 5
                else -> 10
            }

            var startPage = 1
            var sectionIndex = 1
            while (startPage <= pageCount) {
                val endPage = (startPage + pagesPerSection - 1).coerceAtMost(pageCount)
                stripper.startPage = startPage
                stripper.endPage = endPage
                val sectionText = stripper.getText(doc)
                    .replace("\r\n", "\n")
                    .replace("\r", "\n")
                    .replace(Regex("-\\n(?=[a-z])"), "") // rejoin hyphenated line breaks

                val rawBlocks = sectionText
                    .split(Regex("\\n\\s*\\n+"))
                    .map { it.trim() }
                    .filter { it.length >= 2 }

                val paragraphs = TextChunker.splitIntoReadableParagraphs(rawBlocks)
                if (paragraphs.isNotEmpty()) {
                    val label = if (startPage == endPage) {
                        "Page $startPage"
                    } else if (pagesPerSection == pageCount) {
                        "Document"
                    } else {
                        "Section $sectionIndex · Pages $startPage–$endPage"
                    }
                    chapters.add(ParsedChapter(label, paragraphs))
                    sectionIndex++
                }
                startPage = endPage + 1
            }

            if (chapters.isEmpty()) {
                throw IllegalArgumentException(
                    "No selectable text was found in this PDF. Scanned image-only PDFs are not supported yet."
                )
            }

            return ParsedBook(
                title = metaTitle ?: fallbackTitle,
                author = metaAuthor ?: "PDF Document",
                format = BookFormat.PDF,
                chapters = chapters,
                fileSizeBytes = fileSizeBytes
            )
        }
    }
}
