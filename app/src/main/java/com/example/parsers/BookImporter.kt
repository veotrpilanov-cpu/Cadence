package com.example.parsers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.BookFormat

object BookImporter {

    fun importFromUri(context: Context, uri: Uri): ParsedBook {
        val contentResolver = context.contentResolver
        val (displayName, sizeBytes) = queryFileMeta(context, uri)
        val mimeType = contentResolver.getType(uri)
        val format = BookFormat.fromExtensionOrMime(displayName, mimeType)
        val fallbackTitle = displayName
            .substringBeforeLast('.')
            .replace(Regex("[_-]+"), " ")
            .trim()
            .ifBlank { "Untitled Book" }

        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Unable to read the selected file.")

        return inputStream.use { stream ->
            when (format) {
                BookFormat.EPUB -> EpubParser.parse(stream, fallbackTitle, sizeBytes)
                BookFormat.PDF -> PdfParser.parse(context, stream, fallbackTitle, sizeBytes)
                BookFormat.MD -> TextAndMarkdownParser.parse(
                    rawText = stream.bufferedReader(Charsets.UTF_8).readText(),
                    fallbackTitle = fallbackTitle,
                    isMarkdown = true,
                    fileSizeBytes = sizeBytes
                )
                BookFormat.TXT -> TextAndMarkdownParser.parse(
                    rawText = stream.bufferedReader(Charsets.UTF_8).readText(),
                    fallbackTitle = fallbackTitle,
                    isMarkdown = false,
                    fileSizeBytes = sizeBytes
                )
            }
        }
    }

    private fun queryFileMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "book.txt"
        var size = 0L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    name = cursor.getString(nameIndex)
                }
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }
        return name to size
    }
}
