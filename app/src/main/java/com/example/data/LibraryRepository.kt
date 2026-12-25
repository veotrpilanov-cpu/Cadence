package com.example.data

import android.content.Context
import android.net.Uri
import com.example.parsers.BookImporter
import com.example.parsers.SectionClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

class LibraryRepository(
    private val context: Context,
    private val db: CadenceDatabase
) {
    private val bookDao = db.bookDao()
    private val chapterDao = db.chapterDao()
    private val chapterTrackDao = db.chapterTrackDao()
    private val prosodyDao = db.prosodyDao()
    private val bookmarkDao = db.bookmarkDao()

    val audioCacheDir: File by lazy {
        File(context.filesDir, "tts_audio_cache").apply { mkdirs() }
    }

    val chapterTrackDir: File by lazy {
        File(context.filesDir, "audiobook_tracks").apply { mkdirs() }
    }

    fun observeBooks(): Flow<List<BookEntity>> = bookDao.observeAllBooks()

    fun observeBook(bookId: Long): Flow<BookEntity?> = bookDao.observeBook(bookId)

    suspend fun getBook(bookId: Long): BookEntity? = bookDao.getBook(bookId)

    fun observeChapters(bookId: Long): Flow<List<ChapterEntity>> = chapterDao.observeChapters(bookId)

    suspend fun getChapters(bookId: Long): List<ChapterEntity> = chapterDao.getChapters(bookId)

    suspend fun getChapter(bookId: Long, chapterIndex: Int): ChapterEntity? =
        chapterDao.getChapter(bookId, chapterIndex)

    suspend fun setChapterSkipped(chapterId: Long, isSkipped: Boolean) =
        chapterDao.updateChapterSkipped(chapterId, isSkipped)

    fun observeAllChapterTracks(): Flow<List<ChapterAudioTrackEntity>> =
        chapterTrackDao.observeAllTracks()

    fun observeBookTracks(bookId: Long): Flow<List<ChapterAudioTrackEntity>> =
        chapterTrackDao.observeTracksForBook(bookId)

    suspend fun getChapterTracks(bookId: Long): List<ChapterAudioTrackEntity> =
        chapterTrackDao.getTracksForBook(bookId)

    suspend fun getChapterTrack(bookId: Long, chapterIndex: Int): ChapterAudioTrackEntity? =
        chapterTrackDao.getTrack(bookId, chapterIndex)

    suspend fun upsertChapterTrack(track: ChapterAudioTrackEntity) =
        chapterTrackDao.upsertTrack(track)

    suspend fun deleteChapterTrack(bookId: Long, chapterIndex: Int) = withContext(Dispatchers.IO) {
        val existing = chapterTrackDao.getTrack(bookId, chapterIndex)
        if (existing != null) {
            File(existing.audioFilePath).delete()
        }
        chapterTrackDao.deleteTrack(bookId, chapterIndex)
    }

    fun observeChapterProsody(bookId: Long, chapterIndex: Int): Flow<List<ProsodySegmentEntity>> =
        prosodyDao.observeChapterProsody(bookId, chapterIndex)

    suspend fun getChapterProsody(bookId: Long, chapterIndex: Int): List<ProsodySegmentEntity> =
        prosodyDao.getChapterProsody(bookId, chapterIndex)

    suspend fun getProsodySegment(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int
    ): ProsodySegmentEntity? = prosodyDao.getSegment(bookId, chapterIndex, paragraphIndex)

    suspend fun upsertProsodySegment(segment: ProsodySegmentEntity) = prosodyDao.upsertSegment(segment)

    suspend fun upsertProsodySegments(segments: List<ProsodySegmentEntity>) {
        if (segments.isNotEmpty()) prosodyDao.upsertSegments(segments)
    }

    suspend fun updateCachedAudio(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        path: String?,
        voiceId: String?
    ) = prosodyDao.updateCachedAudio(bookId, chapterIndex, paragraphIndex, path, voiceId)

    fun observeAllBookmarks(): Flow<List<BookmarkEntity>> = bookmarkDao.observeAllBookmarks()

    fun observeBookmarksForBook(bookId: Long): Flow<List<BookmarkEntity>> =
        bookmarkDao.observeBookmarksForBook(bookId)

    suspend fun addBookmark(bookmark: BookmarkEntity): Long = bookmarkDao.insertBookmark(bookmark)

    suspend fun deleteBookmark(bookmarkId: Long) = bookmarkDao.deleteBookmark(bookmarkId)

    suspend fun updateProgress(bookId: Long, chapterIndex: Int, paragraphIndex: Int) =
        bookDao.updateProgress(bookId, chapterIndex, paragraphIndex)

    suspend fun importBookFromUri(uri: Uri): Result<BookEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = BookImporter.importFromUri(context, uri)
            val totalParagraphs = parsed.chapters.sumOf { it.paragraphs.size }
            val classified = parsed.chapters.mapIndexed { index, chapter ->
                index to SectionClassifier.classify(
                    title = chapter.title,
                    paragraphs = chapter.paragraphs,
                    chapterIndex = index,
                    totalChapters = parsed.chapters.size
                )
            }
            val firstContentChapter = classified.firstOrNull { !it.second.shouldSkipByDefault }?.first ?: 0

            val entity = BookEntity(
                title = parsed.title,
                author = parsed.author,
                format = parsed.format.name,
                coverColorHex = pickCoverColor(parsed.title),
                chapterCount = parsed.chapters.size,
                totalParagraphs = totalParagraphs,
                currentChapterIndex = firstContentChapter,
                currentParagraphIndex = 0,
                fileSizeBytes = parsed.fileSizeBytes
            )
            val bookId = bookDao.insertBook(entity)
            val chapterEntities = parsed.chapters.mapIndexed { index, chapter ->
                val sec = classified[index].second
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = index,
                    title = chapter.title,
                    paragraphsJoined = chapter.paragraphs.joinToString(ChapterEntity.PARAGRAPH_DELIMITER),
                    sectionType = sec.type.name,
                    isSkipped = sec.shouldSkipByDefault
                )
            }
            chapterDao.insertChapters(chapterEntities)
            entity.copy(id = bookId)
        }
    }

    suspend fun deleteBook(bookId: Long) = withContext(Dispatchers.IO) {
        bookDao.deleteBook(bookId)
        audioCacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("book_${bookId}_")) file.delete()
        }
        chapterTrackDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("track_${bookId}_")) file.delete()
        }
    }

    suspend fun getAudioCacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        val chunkBytes = audioCacheDir.listFiles()?.sumOf { it.length() } ?: 0L
        val trackBytes = chapterTrackDir.listFiles()?.sumOf { it.length() } ?: 0L
        chunkBytes + trackBytes
    }

    suspend fun clearAudioCache() = withContext(Dispatchers.IO) {
        audioCacheDir.listFiles()?.forEach { it.delete() }
        chapterTrackDir.listFiles()?.forEach { it.delete() }
        prosodyDao.clearAllAudioPaths()
        chapterTrackDao.deleteAllTracks()
    }

    fun cacheFileFor(bookId: Long, chapterIndex: Int, paragraphIndex: Int, voiceId: String): File {
        return File(audioCacheDir, "book_${bookId}_ch${chapterIndex}_p${paragraphIndex}_${voiceId}.wav")
    }

    fun chunkCacheFileFor(bookId: Long, chapterIndex: Int, chunkIndex: Int, voiceId: String): File {
        return File(audioCacheDir, "book_${bookId}_ch${chapterIndex}_chunk${chunkIndex}_${voiceId}.wav")
    }

    fun chapterTrackFileFor(
        bookId: Long,
        chapterIndex: Int,
        voiceId: String,
        extension: String = "m4a"
    ): File {
        return File(chapterTrackDir, "track_${bookId}_ch${chapterIndex}_${voiceId}.$extension")
    }

    private fun pickCoverColor(title: String): Long {
        val palette = listOf(
            0xFF6B3F2E, // Russet leather
            0xFF2D4A43, // Forest linen
            0xFF3E4A5C, // Slate cloth
            0xFF7A5638, // Cognac suede
            0xFF5A3D4C, // Plum binding
            0xFF4F5439, // Olive buckram
            0xFF6E4B3A  // Umber calfskin
        )
        val idx = (title.hashCode().let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }) % palette.size
        return palette[idx]
    }
}
