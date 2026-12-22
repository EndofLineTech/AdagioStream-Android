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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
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

    /** A v2 database exactly as the exported schema describes it. Unit tests run in the module folder. */
    private fun createV2(file: File): SQLiteDatabase {
        val schema = Json.parseToJsonElement(
            File("schemas/${NavidromeCacheDatabase::class.java.name}/2.json").readText(),
        ).jsonObject.getValue("database").jsonObject
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        schema.getValue("entities").jsonArray.forEach { entity ->
            val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
            val sqls = listOf(entity.jsonObject.getValue("createSql")) + (entity.jsonObject["indices"]?.jsonArray?.map { it.jsonObject.getValue("createSql") } ?: emptyList())
            sqls.forEach { db.execSQL(it.jsonPrimitive.content.replace("\${TABLE_NAME}", table)) }
        }
        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
        db.version = 2
        return db
    }

    private val bookFiles = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "11", 0.0, 60.0, "m4b", "/dl/abs_book1_11.m4b")))
    private val episodeFiles = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "22", 0.0, 90.0, "mp3", "/dl/abs_episode_show1_ep1_22.mp3")))

    @Test
    fun `2 to 3 keeps every row with its owner, place and files`() = runTest {
        val file = RuntimeEnvironment.getApplication().getDatabasePath(dbName).apply { parentFile!!.mkdirs(); delete() }
        createV2(file).use { db ->
            db.execSQL(
                "INSERT INTO audiobook_downloads (id, accountId, title, author, coverPath, duration, status, filesJson, " +
                    "chaptersJson, currentTime, error, createdAt, updatedAt) VALUES " +
                    "('book1', 'acct-a', 'Book', 'Author', '/dl/abs_book1_cover.webp', 60.0, 'completed', ?, '[]', 42.5, NULL, 1, 2), " +
                    "('episode:show1:ep1', 'acct-b', 'Episode', NULL, NULL, 90.0, 'failed', ?, '[]', 0.0, 'boom', 3, 4)",
                arrayOf(bookFiles, episodeFiles),
            )
        }

        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), NavidromeCacheDatabase::class.java, dbName)
            .addMigrations(NavidromeCacheDatabase.MIGRATION_1_2, NavidromeCacheDatabase.MIGRATION_2_3)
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
}
