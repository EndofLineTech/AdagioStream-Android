package com.adagiostream.android.service.library.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room database for the Navidrome music-library cache + download index (E6),
 * plus the Audiobookshelf offline-download manifest (beads_adagio-59p.1.6).
 *
 * SEPARATE from the JSON [com.adagiostream.android.service.persistence.PersistenceService]
 * (accounts/settings/IPTV), per the ratified baw.1.1 decision.
 *
 * Version 2 adds `audiobook_downloads`; version 3 keys it per account (beads_adagio-aqd3); version 4 adds whose place
 * each download's is (beads_adagio-y99u). `exportSchema = true` writes the schema
 * JSON under `app/schemas/` so each change ships with a diffable migration.
 * Foreign keys are enabled via the open callback so CASCADE deletes actually
 * fire on SQLite.
 */
@Database(
    entities = [
        ArtistEntity::class,
        AlbumEntity::class,
        TrackEntity::class,
        DownloadEntity::class,
        AudiobookDownloadEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
abstract class NavidromeCacheDatabase : RoomDatabase() {

    abstract fun downloadDao(): DownloadDao
    abstract fun libraryDao(): LibraryDao
    abstract fun audiobookDownloadDao(): AudiobookDownloadDao

    companion object {
        const val DB_NAME = "navidrome_cache.db"

        /** v1 → v2: the audiobook download manifest table (beads_adagio-59p.1.6). */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `audiobook_downloads` (
                        `id` TEXT NOT NULL,
                        `accountId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT,
                        `coverPath` TEXT,
                        `duration` REAL,
                        `status` TEXT NOT NULL,
                        `filesJson` TEXT NOT NULL,
                        `chaptersJson` TEXT NOT NULL,
                        `currentTime` REAL NOT NULL,
                        `error` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_audiobook_downloads_status` " +
                        "ON `audiobook_downloads` (`status`)",
                )
            }
        }

        /**
         * v2 → v3 (beads_adagio-aqd3): `audiobook_downloads` keyed by (id, accountId), so each account has its own copy
         * of a book or episode. SQLite can't change a primary key in place: copy every row as it is into a new table,
         * then swap. Every row keeps its owner, place and file paths; no file is touched. The old key was `id` alone,
         * so no two rows can collide on the new one. Room runs it in one transaction: a failure leaves v2 as it was.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val columns = "`id`, `accountId`, `title`, `author`, `coverPath`, `duration`, `status`, `filesJson`, " +
                    "`chaptersJson`, `currentTime`, `error`, `createdAt`, `updatedAt`"
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `audiobook_downloads_new` (
                        `id` TEXT NOT NULL,
                        `accountId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT,
                        `coverPath` TEXT,
                        `duration` REAL,
                        `status` TEXT NOT NULL,
                        `filesJson` TEXT NOT NULL,
                        `chaptersJson` TEXT NOT NULL,
                        `currentTime` REAL NOT NULL,
                        `error` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`, `accountId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("INSERT INTO `audiobook_downloads_new` ($columns) SELECT $columns FROM `audiobook_downloads`")
                db.execSQL("DROP TABLE `audiobook_downloads`")
                db.execSQL("ALTER TABLE `audiobook_downloads_new` RENAME TO `audiobook_downloads`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_audiobook_downloads_status` " +
                        "ON `audiobook_downloads` (`status`)",
                )
            }
        }

        /**
         * v3 → v4 (beads_adagio-y99u): `placeUser`, whose place a download's `currentTime` is. Nullable, no default,
         * no backfill: every existing place is kept, with no user, which means the account's current user's. Rows and
         * files are untouched. Undo: a build before v4 can't open a v4 database (no way down), so drop the column
         * by hand (SQLite 3.35+) and stamp v3.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `audiobook_downloads` ADD COLUMN `placeUser` TEXT")
            }
        }

        /**
         * v4 → v5 (beads_adagio-z79a): `placeAt`, when a download's place was saved. Nullable, no backfill: every
         * existing place is kept with no time, as before. Undo: as v4.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `audiobook_downloads` ADD COLUMN `placeAt` INTEGER")
            }
        }

        /**
         * Builds the production database. SQLite disables foreign-key enforcement
         * by default per-connection, so the callback turns it on for CASCADE.
         *
         * No destructive fallback, up or down (beads_adagio-grgw): a missing migration must fail, never wipe the
         * download index and orphan every music and book file. A database from a newer build has no way down here, so
         * Room refuses to open it (IllegalStateException) and leaves it as it is.
         */
        fun build(context: Context, name: String = DB_NAME): NavidromeCacheDatabase =
            Room.databaseBuilder(context, NavidromeCacheDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA foreign_keys = ON")
                    }
                })
                .build()
    }
}
