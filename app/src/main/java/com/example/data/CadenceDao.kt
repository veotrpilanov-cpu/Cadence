package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY lastReadAt DESC")
    fun observeAllBooks(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE id = :bookId")
    fun observeBook(bookId: Long): Flow<BookEntity?>

    @Query("SELECT * FROM books WHERE id = :bookId")
    suspend fun getBook(bookId: Long): BookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBook(book: BookEntity): Long

    @Query(
        "UPDATE books SET currentChapterIndex = :chapterIndex, currentParagraphIndex = :paragraphIndex, lastReadAt = :timestamp WHERE id = :bookId"
    )
    suspend fun updateProgress(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        timestamp: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBook(bookId: Long)
}

@Dao
interface ChapterDao {
    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    fun observeChapters(bookId: Long): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    suspend fun getChapters(bookId: Long): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND chapterIndex = :chapterIndex LIMIT 1")
    suspend fun getChapter(bookId: Long, chapterIndex: Int): ChapterEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Query("UPDATE chapters SET isSkipped = :isSkipped WHERE id = :chapterId")
    suspend fun updateChapterSkipped(chapterId: Long, isSkipped: Boolean)
}

@Dao
interface ChapterTrackDao {
    @Query("SELECT * FROM chapter_audio_tracks")
    fun observeAllTracks(): Flow<List<ChapterAudioTrackEntity>>

    @Query("SELECT * FROM chapter_audio_tracks WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    fun observeTracksForBook(bookId: Long): Flow<List<ChapterAudioTrackEntity>>

    @Query("SELECT * FROM chapter_audio_tracks WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    suspend fun getTracksForBook(bookId: Long): List<ChapterAudioTrackEntity>

    @Query("SELECT * FROM chapter_audio_tracks WHERE bookId = :bookId AND chapterIndex = :chapterIndex LIMIT 1")
    suspend fun getTrack(bookId: Long, chapterIndex: Int): ChapterAudioTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTrack(track: ChapterAudioTrackEntity)

    @Query("DELETE FROM chapter_audio_tracks WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun deleteTrack(bookId: Long, chapterIndex: Int)

    @Query("DELETE FROM chapter_audio_tracks")
    suspend fun deleteAllTracks()
}

@Dao
interface ProsodyDao {
    @Query("SELECT * FROM prosody_segments WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    fun observeChapterProsody(bookId: Long, chapterIndex: Int): Flow<List<ProsodySegmentEntity>>

    @Query("SELECT * FROM prosody_segments WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun getChapterProsody(bookId: Long, chapterIndex: Int): List<ProsodySegmentEntity>

    @Query(
        "SELECT * FROM prosody_segments WHERE bookId = :bookId AND chapterIndex = :chapterIndex AND paragraphIndex = :paragraphIndex LIMIT 1"
    )
    suspend fun getSegment(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int
    ): ProsodySegmentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegment(segment: ProsodySegmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegments(segments: List<ProsodySegmentEntity>)

    @Query(
        "UPDATE prosody_segments SET cachedAudioPath = :path, cachedVoiceId = :voiceId WHERE bookId = :bookId AND chapterIndex = :chapterIndex AND paragraphIndex = :paragraphIndex"
    )
    suspend fun updateCachedAudio(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        path: String?,
        voiceId: String?
    )

    @Query("UPDATE prosody_segments SET cachedAudioPath = NULL, cachedVoiceId = NULL")
    suspend fun clearAllAudioPaths()
}

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun observeAllBookmarks(): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE bookId = :bookId ORDER BY chapterIndex ASC, paragraphIndex ASC")
    fun observeBookmarksForBook(bookId: Long): Flow<List<BookmarkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long

    @Query("DELETE FROM bookmarks WHERE id = :bookmarkId")
    suspend fun deleteBookmark(bookmarkId: Long)
}
