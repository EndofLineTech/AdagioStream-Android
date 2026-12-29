package com.adagiostream.android.service.library.db

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.adagiostream.android.service.download.AudiobookDownloadFile
import com.adagiostream.android.service.download.encodeManifestFiles
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Every upgrade path to the current version keeps the data (beads_adagio-grgw), and a database from a newer build is
 * refused, never wiped.
 *
 * v2 → v3 (beads_adagio-aqd3): `audiobook_downloads` keyed by (id, accountId). Every row keeps its owner, place and
 * file paths, and after it two accounts can each have a copy of one item.
 *
 * The v2 database is built from the exported `schemas/…/2.json`, as MigrationTestHelper would. Not MigrationTestHelper
 * itself: it reads the schemas from assets, and Robolectric only sees the app's own merged assets, not test ones.
 * Opening it with Room runs the migration and then Room's own check of the result against the v3 entities, which
 * throws on any difference (what `runMigrationsAndValidate` checks).
 */
@RunWith(RobolectricTestRunner::class)
class NavidromeCacheMigrationTest {

    private val dbName = "migration-test.db"

    private val schemaDir = File("schemas/${NavidromeCacheDatabase::class.java.name}")

    /** The current version: the newest exported schema. */
    private val current = schemaDir.listFiles()!!.mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }.max()

    private fun freshFile(name: String = dbName): File =
        RuntimeEnvironment.getApplication().getDatabasePath(name).apply { parentFile!!.mkdirs(); delete() }

    private fun createV2(file: File): SQLiteDatabase = createAt(2, file)

    /**
     * A database exactly as the exported schema [version] describes it, stamped [stamp]. Unit tests run in the module
     * folder.
     */
    private fun createAt(version: Int, file: File, stamp: Int = version): SQLiteDatabase {
        val schema = Json.parseToJsonElement(
            File(schemaDir, "$version.json").readText(),
        ).jsonObject.getValue("database").jsonObject
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        schema.getValue("entities").jsonArray.forEach { entity ->
            val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
            val sqls = listOf(entity.jsonObject.getValue("createSql")) + (entity.jsonObject["indices"]?.jsonArray?.map { it.jsonObject.getValue("createSql") } ?: emptyList())
            sqls.forEach { db.execSQL(it.jsonPrimitive.content.replace("\${TABLE_NAME}", table)) }
        }
        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
        db.version = stamp
        return db
    }

    private val bookFiles = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "11", 0.0, 60.0, "m4b", "/dl/abs_book1_11.m4b")))
    private val episodeFiles = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "22", 0.0, 90.0, "mp3", "/dl/abs_episode_show1_ep1_22.mp3")))

    @Test
    fun `2 to 3 keeps every row with its owner, place and files`() = runTest {
        createV2(freshFile()).use { db ->
            db.execSQL(
                "INSERT INTO audiobook_downloads (id, accountId, title, author, coverPath, duration, status, filesJson, " +
                    "chaptersJson, currentTime, error, createdAt, updatedAt) VALUES " +
                    "('book1', 'acct-a', 'Book', 'Author', '/dl/abs_book1_cover.webp', 60.0, 'completed', ?, '[]', 42.5, NULL, 1, 2), " +
                    "('episode:show1:ep1', 'acct-b', 'Episode', NULL, NULL, 90.0, 'failed', ?, '[]', 0.0, 'boom', 3, 4)",
                arrayOf(bookFiles, episodeFiles),
            )
        }

        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), NavidromeCacheDatabase::class.java, dbName)
            .addMigrations(NavidromeCacheDatabase.MIGRATION_1_2, NavidromeCacheDatabase.MIGRATION_2_3, NavidromeCacheDatabase.MIGRATION_3_4, NavidromeCacheDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.audiobookDownloadDao()
            assertEquals(
                AudiobookDownloadEntity(
                    id = "book1", accountId = "acct-a", title = "Book", author = "Author",
                    coverPath = "/dl/abs_book1_cover.webp", duration = 60.0, status = "completed",
                    filesJson = bookFiles, chaptersJson = "[]", currentTime = 42.5, error = null, createdAt = 1, updatedAt = 2,
                ),
                dao.getById("book1", "acct-a"),
            )
            assertEquals(
                AudiobookDownloadEntity(
                    id = "episode:show1:ep1", accountId = "acct-b", title = "Episode", duration = 90.0, status = "failed",
                    filesJson = episodeFiles, chaptersJson = "[]", currentTime = 0.0, error = "boom", createdAt = 3, updatedAt = 4,
                ),
                dao.getById("episode:show1:ep1", "acct-b"),
            )
            assertEquals(2, dao.getAll().size)

            // The new key: another account's copy of book1 is a row of its own.
            dao.insertIfAbsent(AudiobookDownloadEntity(id = "book1", accountId = "acct-b", title = "Book", status = "queued", createdAt = 5, updatedAt = 5))
            assertEquals(setOf("acct-a", "acct-b"), dao.getAll().filter { it.id == "book1" }.map { it.accountId }.toSet())
            assertEquals(42.5, dao.getById("book1", "acct-a")!!.currentTime, 1e-9)
        } finally {
            db.close()
        }
    }

    /** beads_adagio-y99u: every place is kept, with no user, which is the account's current user's. */
    @Test
    fun `3 to 4 keeps every download with its place, and no user`() = runTest {
        createAt(3, freshFile()).use { db ->
            db.execSQL(
                "INSERT INTO audiobook_downloads (id, accountId, title, author, coverPath, duration, status, filesJson, " +
                    "chaptersJson, currentTime, error, createdAt, updatedAt) VALUES " +
                    "('book1', 'acct-a', 'Book', 'Author', '/dl/abs_book1_cover.webp', 60.0, 'completed', ?, '[]', 42.5, NULL, 1, 2), " +
                    "('book1', 'acct-b', 'Book', NULL, NULL, 60.0, 'completed', ?, '[]', 7.0, NULL, 3, 4)",
                arrayOf(bookFiles, bookFiles),
            )
        }
        val db = NavidromeCacheDatabase.build(RuntimeEnvironment.getApplication(), dbName)
        try {
            val dao = db.audiobookDownloadDao()
            assertEquals(
                AudiobookDownloadEntity(
                    id = "book1", accountId = "acct-a", title = "Book", author = "Author",
                    coverPath = "/dl/abs_book1_cover.webp", duration = 60.0, status = "completed",
                    filesJson = bookFiles, chaptersJson = "[]", currentTime = 42.5, error = null, createdAt = 1, updatedAt = 2,
                    placeUser = null,
                ),
                dao.getById("book1", "acct-a"),
            )
            assertEquals(7.0, dao.getById("book1", "acct-b")!!.currentTime, 1e-9)
            assertEquals(2, dao.getAll().size)
        } finally {
            db.close()
        }
    }

    /** beads_adagio-z79a: every download keeps its place and user, with no time. */
    @Test
    fun `4 to 5 keeps every download with its place and user, and no time`() = runTest {
        createAt(4, freshFile()).use { db ->
            db.execSQL(
                "INSERT INTO audiobook_downloads (id, accountId, title, author, coverPath, duration, status, filesJson, " +
                    "chaptersJson, currentTime, error, createdAt, updatedAt, placeUser) VALUES " +
                    "('book1', 'acct-a', 'Book', 'Author', '/dl/abs_book1_cover.webp', 60.0, 'completed', ?, '[]', 42.5, NULL, 1, 2, 'hash-a'), " +
                    "('episode:show1:ep1', 'acct-b', 'Episode', NULL, NULL, 90.0, 'queued', ?, '[]', 0.0, NULL, 3, 4, NULL)",
                arrayOf(bookFiles, episodeFiles),
            )
        }
        val db = NavidromeCacheDatabase.build(RuntimeEnvironment.getApplication(), dbName)
        try {
            val dao = db.audiobookDownloadDao()
            assertEquals(
                AudiobookDownloadEntity(
                    id = "book1", accountId = "acct-a", title = "Book", author = "Author",
                    coverPath = "/dl/abs_book1_cover.webp", duration = 60.0, status = "completed",
                    filesJson = bookFiles, chaptersJson = "[]", currentTime = 42.5, error = null, createdAt = 1, updatedAt = 2,
                    placeUser = "hash-a", placeAt = null,
                ),
                dao.getById("book1", "acct-a"),
            )
            assertEquals(
                AudiobookDownloadEntity(
                    id = "episode:show1:ep1", accountId = "acct-b", title = "Episode", duration = 90.0, status = "queued",
                    filesJson = episodeFiles, chaptersJson = "[]", currentTime = 0.0, createdAt = 3, updatedAt = 4,
                ),
                dao.getById("episode:show1:ep1", "acct-b"),
            )
            assertEquals(2, dao.getAll().size)
        } finally {
            db.close()
        }
    }

    /** A finished music download, as every version since v1 stores it. */
    private fun SQLiteDatabase.insertMusicDownload() = execSQL(
        "INSERT INTO downloads (id, status, localPath, resumeOffset, bytesTotal, error, createdAt, updatedAt) " +
            "VALUES ('t1', 'completed', '/dl/t1.mp3', 0, 4242, NULL, 1, 2)",
    )

    // A fresh install of each earlier version, opened by the app's own builder (own file: the test app opens the real one) (its migration list, no fallback):
    // Room migrates it to the current version and checks the result, and the music download is still there.
    @Test
    fun `every earlier version upgrades to the current one and keeps its music downloads`() = runTest {
        for (from in 1 until current) {
            createAt(from, freshFile()).use { it.insertMusicDownload() }
            val db = NavidromeCacheDatabase.build(RuntimeEnvironment.getApplication(), dbName)
            try {
                assertEquals("from v$from", "/dl/t1.mp3", db.downloadDao().getById("t1")?.localPath)
                assertEquals("from v$from", 0, db.audiobookDownloadDao().getAll().size)
                assertEquals("from v$from", current, db.openHelper.readableDatabase.version)
            } finally {
                db.close()
            }
        }
    }

    // A database from a newer build (a rollback): no migration down exists, so Room refuses to open it. It must be a
    // refusal, never a wipe: every music and book download row is still there afterwards.
    @Test
    fun `a database from a newer version is refused and kept as it is`() = runTest {
        val file = freshFile()
        createAt(current, file, stamp = current + 1).use { it.insertMusicDownload() }

        val db = NavidromeCacheDatabase.build(RuntimeEnvironment.getApplication(), dbName)
        try {
            val refused = runCatching { db.downloadDao().getAll() }.exceptionOrNull()
            assertTrue("$refused", refused is IllegalStateException)
        } finally {
            db.close()
        }

        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(current + 1, raw.version)
            raw.rawQuery("SELECT localPath FROM downloads WHERE id = 't1'", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("/dl/t1.mp3", c.getString(0))
            }
        }
    }
}
