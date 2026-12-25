package com.example.parsers

import android.text.Html
import android.util.Xml
import com.example.data.BookFormat
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipInputStream

object EpubParser {

    fun parse(inputStream: InputStream, fallbackTitle: String, fileSizeBytes: Long): ParsedBook {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(inputStream.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val key = normalizeZipPath(entry.name)
                    val out = ByteArrayOutputStream()
                    zip.copyTo(out)
                    entries[key] = out.toByteArray()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        require(entries.isNotEmpty()) { "This EPUB archive appears to be empty or corrupted." }

        val containerBytes = entries["meta-inf/container.xml"]
            ?: throw IllegalArgumentException("Invalid EPUB: missing container.xml metadata.")
        val opfPathRaw = parseContainerOpfPath(containerBytes)
            ?: throw IllegalArgumentException("Invalid EPUB: could not locate package manifest.")
        val opfKey = normalizeZipPath(opfPathRaw)
        val opfBytes = entries[opfKey]
            ?: throw IllegalArgumentException("Invalid EPUB: package document not found.")

        val opfDir = opfKey.substringBeforeLast('/', "")
        val packageInfo = parseOpf(opfBytes)
        val title = packageInfo.title?.ifBlank { null } ?: fallbackTitle
        val author = packageInfo.author?.ifBlank { null } ?: "Unknown Author"

        val chapters = mutableListOf<ParsedChapter>()
        var chapterCounter = 1

        for (itemId in packageInfo.spineIds) {
            val hrefRaw = packageInfo.manifest[itemId] ?: continue
            val decodedHref = runCatching { URLDecoder.decode(hrefRaw, "UTF-8") }.getOrDefault(hrefRaw)
            val resolvedPath = normalizeZipPath(
                if (opfDir.isEmpty()) decodedHref else "$opfDir/$decodedHref"
            )
            val htmlBytes = entries[resolvedPath] ?: continue
            val htmlContent = htmlBytes.toString(Charsets.UTF_8)
            val (chapterTitle, paragraphs) = extractChapterFromXhtml(htmlContent, chapterCounter)
            if (paragraphs.isNotEmpty()) {
                chapters.add(ParsedChapter(chapterTitle, paragraphs))
                chapterCounter++
            }
        }

        require(chapters.isNotEmpty()) { "Could not extract readable chapters from this EPUB." }

        return ParsedBook(
            title = title,
            author = author,
            format = BookFormat.EPUB,
            chapters = chapters,
            fileSizeBytes = fileSizeBytes
        )
    }

    private data class OpfInfo(
        val title: String?,
        val author: String?,
        val manifest: Map<String, String>,
        val spineIds: List<String>
    )

    private fun parseContainerOpfPath(xmlBytes: ByteArray): String? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name.equals("rootfile", ignoreCase = true)) {
                val fullPath = parser.getAttributeValue(null, "full-path")
                if (!fullPath.isNullOrBlank()) return fullPath
            }
            event = parser.next()
        }
        return null
    }

    private fun parseOpf(xmlBytes: ByteArray): OpfInfo {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")

        var title: String? = null
        var author: String? = null
        val manifest = mutableMapOf<String, String>()
        val spineIds = mutableListOf<String>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val localName = parser.name.substringAfter(':').lowercase()
                when (localName) {
                    "title" -> if (title.isNullOrBlank()) title = parser.nextText().trim()
                    "creator" -> if (author.isNullOrBlank()) author = parser.nextText().trim()
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        val mediaType = parser.getAttributeValue(null, "media-type") ?: ""
                        if (!id.isNullOrBlank() && !href.isNullOrBlank() &&
                            (mediaType.contains("html") || mediaType.contains("xml") || href.endsWith(".xhtml", true) || href.endsWith(".html", true) || href.endsWith(".htm", true))
                        ) {
                            manifest[id] = href.substringBefore('#')
                        }
                    }
                    "itemref" -> {
                        val idRef = parser.getAttributeValue(null, "idref")
                        if (!idRef.isNullOrBlank()) spineIds.add(idRef)
                    }
                }
            }
            event = parser.next()
        }
        return OpfInfo(title, author, manifest, spineIds)
    }

    private fun extractChapterFromXhtml(xhtml: String, index: Int): Pair<String, List<String>> {
        // Remove script, style, and head blocks cleanly
        val bodyOnly = xhtml
            .replace(Regex("(?is)<head[^>]*>.*?</head>"), "")
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), "")
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), "")

        val headingMatch = Regex("(?is)<h[1-3][^>]*>(.*?)</h[1-3]>").find(bodyOnly)
        val detectedHeading = headingMatch?.groupValues?.get(1)
            ?.let { stripTags(it) }
            ?.takeIf { it.isNotBlank() && it.length <= 90 }

        val semanticBlockRegex = Regex("(?is)<(p|blockquote|li|h[1-4])[^>]*>(.*?)</\\1>")
        val divRegex = Regex("(?is)<div[^>]*>(.*?)</div>")
        val rawBlocks = mutableListOf<String>()
        val semanticMatches = semanticBlockRegex.findAll(bodyOnly).toList()

        if (semanticMatches.isNotEmpty()) {
            for (m in semanticMatches) {
                val text = stripTags(m.groupValues[2])
                if (text.length >= 2) {
                    rawBlocks.add(text)
                }
            }
        } else {
            val divMatches = divRegex.findAll(bodyOnly).toList()
            if (divMatches.isNotEmpty()) {
                for (m in divMatches) {
                    val inner = m.groupValues[1]
                    if (inner.contains("<div", ignoreCase = true)) continue
                    val text = stripTags(inner)
                    if (text.length >= 2) {
                        rawBlocks.add(text)
                    }
                }
            } else {
                val fallback = stripTags(bodyOnly)
                if (fallback.isNotBlank()) {
                    rawBlocks.addAll(fallback.split(Regex("\\n\\s*\\n+")))
                }
            }
        }

        val paragraphs = TextChunker.splitIntoReadableParagraphs(rawBlocks)
            .filter { it.length >= 3 }

        val title = detectedHeading ?: "Chapter $index"
        return title to paragraphs
    }

    private fun stripTags(html: String): String {
        val withBreaks = html.replace(Regex("(?is)<br\\s*/?>"), "\n")
        return Html.fromHtml(withBreaks, Html.FROM_HTML_MODE_LEGACY)
            .toString()
            .replace('\u00A0', ' ')
            .replace(Regex("[ \t]+"), " ")
            .trim()
    }

    private fun normalizeZipPath(raw: String): String {
        val segments = raw.replace('\\', '/').split('/')
        val resolved = ArrayDeque<String>()
        for (seg in segments) {
            when {
                seg.isEmpty() || seg == "." -> continue
                seg == ".." -> if (resolved.isNotEmpty()) resolved.removeLast()
                else -> resolved.addLast(seg.lowercase())
            }
        }
        return resolved.joinToString("/")
    }
}
