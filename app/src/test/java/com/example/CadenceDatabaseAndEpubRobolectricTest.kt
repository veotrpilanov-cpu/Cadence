package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.BookEntity
import com.example.data.CadenceDatabase
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ChapterEntity
import com.example.data.LibraryRepository
import com.example.parsers.EpubParser
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CadenceDatabaseAndEpubRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: CadenceDatabase
    private lateinit var repo: LibraryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, CadenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = LibraryRepository(context, db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun repository_handlesSkipFlagsTracksAndCascadeDelete() = runTest {
        val bookId = db.bookDao().insertBook(
            BookEntity(
                title = "The Lantern",
                author = "A. Author",
                format = "EPUB",
                coverColorHex = 0xFF6B3F2EL,
                chapterCount = 2,
                totalParagraphs = 2
            )
        )
        db.chapterDao().insertChapters(
            listOf(
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = 0,
                    title = "Table of Contents",
                    paragraphsJoined = "Chapter 1",
                    sectionType = "TOC",
                    isSkipped = true
                ),
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = 1,
                    title = "Chapter 1",
                    paragraphsJoined = "The tide came in slowly.",
                    sectionType = "CONTENT",
                    isSkipped = false
                )
            )
        )

        val chapters = repo.getChapters(bookId)
        assertEquals(2, chapters.size)
        assertTrue(chapters[0].isSkipped)
        assertFalse(chapters[1].isSkipped)

        repo.setChapterSkipped(chapters[0].id, false)
        assertFalse(repo.getChapter(bookId, 0)!!.isSkipped)

        // Default stored track path uses compressed .m4a extension; wav fallback stays selectable
        val defaultTrackFile = repo.chapterTrackFileFor(bookId, 1, "Kore")
        assertTrue(defaultTrackFile.name.endsWith(".m4a"))
        val wavFallbackFile = repo.chapterTrackFileFor(bookId, 1, "Kore", "wav")
        assertTrue(wavFallbackFile.name.endsWith(".wav"))
        assertEquals("cadence_process_book_$bookId", com.example.narration.BookProcessingWorker.uniqueWorkName(bookId))
        assertTrue(com.example.data.ReaderPreferences().singlePassLiveProsody)

        // Create a dummy stored track file & verify deleteChapterTrack removes both file and row
        val trackFile = defaultTrackFile
        trackFile.parentFile?.mkdirs()
        trackFile.writeBytes(ByteArray(256))
        repo.upsertChapterTrack(
            ChapterAudioTrackEntity(
                bookId = bookId,
                chapterIndex = 1,
                voiceId = "Kore",
                audioFilePath = trackFile.absolutePath,
                durationMs = 4500L,
                sizeBytes = trackFile.length(),
                paragraphTimingsJson = """[{"p":0,"s":0,"e":4500}]"""
            )
        )
        assertNotNull(repo.getChapterTrack(bookId, 1))
        repo.deleteChapterTrack(bookId, 1)
        assertNull(repo.getChapterTrack(bookId, 1))
        assertFalse(trackFile.exists())

        // Cascade delete book removes chapters and chunk cache files
        val chunkFile = repo.cacheFileFor(bookId, 1, 0, "Kore").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(128))
        }
        repo.deleteBook(bookId)
        assertNull(repo.getBook(bookId))
        assertTrue(repo.getChapters(bookId).isEmpty())
        assertFalse(chunkFile.exists())
    }

    @Test
    fun migration1To2_preservesExistingDataAndCreatesTrackTable() {
        val dbName = "migration_test_${System.nanoTime()}.db"
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `books` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `author` TEXT NOT NULL,
                            `format` TEXT NOT NULL,
                            `coverColorHex` INTEGER NOT NULL,
                            `chapterCount` INTEGER NOT NULL,
                            `totalParagraphs` INTEGER NOT NULL,
                            `currentChapterIndex` INTEGER NOT NULL,
                            `currentParagraphIndex` INTEGER NOT NULL,
                            `addedAt` INTEGER NOT NULL,
                            `lastReadAt` INTEGER NOT NULL,
                            `fileSizeBytes` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `chapters` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `bookId` INTEGER NOT NULL,
                            `chapterIndex` INTEGER NOT NULL,
                            `title` TEXT NOT NULL,
                            `paragraphsJoined` TEXT NOT NULL,
                            FOREIGN KEY(`bookId`) REFERENCES `books`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                        )
                        """.trimIndent()
                    )
                    db.execSQL("INSERT INTO books VALUES (1, 'Old Book', 'Author', 'TXT', 123, 1, 1, 0, 0, 1000, 1000, 50)")
                    db.execSQL("INSERT INTO chapters VALUES (1, 1, 0, 'Chapter 1', 'Preserved paragraph.')")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val sqliteDb = helper.writableDatabase
        try {
            CadenceDatabase.MIGRATION_1_2.migrate(sqliteDb)

            sqliteDb.query("SELECT title, sectionType, isSkipped FROM chapters WHERE bookId = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Chapter 1", cursor.getString(0))
                assertEquals("CONTENT", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
            }

            sqliteDb.execSQL(
                "INSERT INTO chapter_audio_tracks (bookId, chapterIndex, voiceId, audioFilePath, durationMs, sizeBytes, paragraphTimingsJson, createdAt) " +
                    "VALUES (1, 0, 'Kore', '/tmp/t.wav', 1000, 2000, '[]', 1000)"
            )
            sqliteDb.query("SELECT voiceId, durationMs FROM chapter_audio_tracks WHERE bookId = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Kore", cursor.getString(0))
                assertEquals(1000L, cursor.getLong(1))
            }
        } finally {
            sqliteDb.close()
            helper.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun epubParser_extractsMetadataAndChaptersInSpineOrder() {
        val epubBytes = buildMinimalEpub()
        val parsed = EpubParser.parse(ByteArrayInputStream(epubBytes), "fallback", epubBytes.size.toLong())

        assertEquals("Sea Glass", parsed.title)
        assertEquals("Elena Vance", parsed.author)
        assertEquals(2, parsed.chapters.size)
        assertEquals("Contents", parsed.chapters[0].title)
        assertEquals("Harbor Lights", parsed.chapters[1].title)

        val body = parsed.chapters[1].paragraphs.joinToString(" ")
        assertTrue(body.contains("warm amber"))
        assertTrue(body.contains("salt & wind"))
        assertFalse(body.contains("alert("))
    }

    private fun buildMinimalEpub(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(path: String, content: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            add(
                "META-INF/container.xml",
                """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent()
            )
            add(
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Sea Glass</dc:title>
                    <dc:creator>Elena Vance</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="toc" href="toc.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="toc"/>
                    <itemref idref="ch1"/>
                  </spine>
                </package>
                """.trimIndent()
            )
            add(
                "OEBPS/toc.xhtml",
                """
                <html><body><h1>Contents</h1><p>Chapter 1</p></body></html>
                """.trimIndent()
            )
            add(
                "OEBPS/ch1.xhtml",
                """
                <html><head><title>Ignored</title></head>
                <body>
                  <script>alert('bad')</script>
                  <div>
                    <h1>Harbor Lights</h1>
                    <p>The beacon cast a warm amber beam across the salt &amp; wind.</p>
                  </div>
                </body></html>
                """.trimIndent()
            )
        }
        return out.toByteArray()
    }
}
