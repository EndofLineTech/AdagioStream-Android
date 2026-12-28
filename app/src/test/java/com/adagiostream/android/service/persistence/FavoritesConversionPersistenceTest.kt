package com.adagiostream.android.service.persistence

import com.adagiostream.android.testutil.FakeAndroidKeyStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** beads_adagio-bxtw: the favourites file by channel ID, and the copy of the old one. */
@RunWith(RobolectricTestRunner::class)
class FavoritesConversionPersistenceTest {
    @get:Rule
    val keyStore = FakeAndroidKeyStore()

    private val context = RuntimeEnvironment.getApplication()
    private val service = PersistenceService(context, Json { ignoreUnknownKeys = true }, isUpgradeInstall = { false })
    private val oldFile = File(context.filesDir, "favorites.json")
    private val newFile = File(context.filesDir, "favorite_channels.json")
    private val copy = File(context.noBackupFilesDir, "favorites_before_ids.json")
    private val GONE = "Gone|http://h.example/live/fan/made-up-pw/9.ts"
    private val oldText = """["One|http://h.example/live/fan/made-up-pw/1.ts","Gone|http://h.example/live/fan/made-up-pw/9.ts"]"""

    @Test
    fun `converting keeps the old file aside, out of backups, and leaves no login in the favourites`() = runTest {
        oldFile.writeText(oldText)
        assertTrue(service.favoritesNeedConversion())
        assertEquals(listOf("One|http://h.example/live/fan/made-up-pw/1.ts", "Gone|http://h.example/live/fan/made-up-pw/9.ts"), service.loadFavoriteIds())

        service.convertFavorites(listOf("a:1", "old:1"))

        assertFalse(service.favoritesNeedConversion())
        assertFalse(oldFile.exists())
        assertFalse(newFile.readText().contains("made-up-pw"))
        assertEquals(listOf("a:1", "old:1"), service.loadFavoriteIds())
        assertEquals(context.noBackupFilesDir, copy.parentFile)
        // cahj B3 and item 4: only the one not matched, and without its login: a hash of it, and its export name.
        assertFalse(copy.readText().contains("made-up-pw"))
        val kept = service.loadOldFavorites()
        assertEquals("", kept[0])
        assertEquals(oldFavoriteHash(GONE), oldFavoriteHash(kept[1]))
        val exported = service.loadForExport().favorites
        assertEquals("a:1", exported[0])
        assertEquals("Gone|http://h.example (.ts)", exportedFavorite(exported[1]))

        // Every entry converted: the copy goes.
        service.saveFavoriteIds(listOf("a:1", "a:9"))
        assertFalse(copy.exists())
    }

    @Test
    fun `with every entry matched, no copy is kept`() = runTest {
        oldFile.writeText(oldText)
        service.convertFavorites(listOf("a:1", "a:9"))
        assertFalse(copy.exists())
        assertFalse(oldFile.exists())
    }

    @Test
    fun `Delete All My Data removes the copy and the favourites`() = runTest {
        oldFile.writeText(oldText)
        service.convertFavorites(listOf("old:0", "old:1"))
        assertTrue(copy.exists())

        service.deleteAllData()

        assertFalse(copy.exists())
        assertFalse(newFile.exists())
    }

    @Test
    fun `Clear All Favorites removes the copy too`() = runTest {
        oldFile.writeText(oldText)
        service.convertFavorites(listOf("old:0"))

        service.clearAllFavorites()

        assertFalse(copy.exists())
        assertFalse(newFile.exists())
        assertFalse(service.favoritesNeedConversion())
    }

    @Test
    fun `a new install stores by channel ID`() = runTest {
        assertFalse(service.favoritesNeedConversion())
        service.saveFavoriteIds(listOf("a:1"))
        assertFalse(oldFile.exists())
        assertEquals(listOf("a:1"), service.loadFavoriteIds())
    }

    /** F2: as before this change, a broken file is replaced only by a save, which keeps a copy of it. */
    @Test
    fun `a broken old file is not converted, and kept as before`() = runTest {
        oldFile.writeText("[\"broken")
        assertEquals(emptyList<String>(), service.loadFavoriteIds())

        assertTrue(runCatching { service.convertFavorites(emptyList()) }.isFailure)
        assertEquals("[\"broken", oldFile.readText())
        assertFalse(copy.exists())
        assertFalse(newFile.exists())
        assertTrue(service.favoritesNeedConversion())

        service.saveFavoriteIds(listOf("x"))
        val aside = context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith("favorites.json.") }
        assertEquals(listOf("[\"broken"), aside.map { it.readText() })
    }

    /** ey3n: what a playlist entry's rename waits for. */
    @Test
    fun `the old favourites not matched yet are the old file, then the kept ones still named`() = runTest {
        assertEquals(emptyList<String>(), service.pendingOldFavorites())
        oldFile.writeText(oldText)
        assertEquals(service.loadFavoriteIds(), service.pendingOldFavorites())

        service.convertFavorites(listOf("a:1", "old:1"))
        assertEquals(listOf(oldFavoriteHash(GONE)), service.pendingOldFavorites().map(::oldFavoriteHash))

        service.saveFavoriteIds(listOf("a:1", "a:9"))
        assertEquals(emptyList<String>(), service.pendingOldFavorites())
    }

    /** cahj: a copy kept by an earlier build holds logins; the next load hashes it, saves keep only what is needed. */
    @Test
    fun `a kept copy with logins is hashed at the next load, and keeps only the entries still needed`() = runTest {
        newFile.writeText("""["old:0","a:2","old:1"]""")
        copy.writeText(oldText)

        assertEquals(listOf("old:0", "a:2", "old:1"), service.loadFavoriteIds())
        assertFalse(copy.readText().contains("made-up-pw"))
        assertEquals(oldText.removeSurrounding("[\"", "\"]").split("\",\"").map(::oldFavoriteHash), service.loadOldFavorites().map(::oldFavoriteHash))

        service.saveFavoriteIds(listOf("a:2", "old:1"))
        assertEquals(listOf("", oldFavoriteHash(GONE)), service.loadOldFavorites().map { if (it.isEmpty()) it else oldFavoriteHash(it) })

        service.saveFavoriteIds(listOf("a:2"))
        assertFalse(copy.exists())
    }

    /** cahj B4: favourites the old app saved after a downgrade are converted, and the converted ones stay. */
    @Test
    fun `after a downgrade and upgrade, favourites of both versions are kept`() = runTest {
        oldFile.writeText(oldText)
        service.convertFavorites(listOf("a:1", "old:1"))
        // The old app again: it knows only favorites.json.
        oldFile.writeText("""["One|http://h.example/live/fan/made-up-pw/1.ts","Three|http://h.example/live/fan/made-up-pw/3.ts","Four|http://h.example/live/fan/made-up-pw/4.ts"]""")

        assertTrue(service.favoritesNeedConversion())
        assertEquals(3, service.loadFavoriteIds().size)
        assertEquals(listOf(oldFavoriteHash(GONE), oldFavoriteHash("One|http://h.example/live/fan/made-up-pw/1.ts"), oldFavoriteHash("Three|http://h.example/live/fan/made-up-pw/3.ts"), oldFavoriteHash("Four|http://h.example/live/fan/made-up-pw/4.ts")).toSet(),
            service.pendingOldFavorites().map(::oldFavoriteHash).toSet())

        // One is a:1 again, one favourite; Three matched to b:3; Four not yet.
        assertEquals(listOf("a:1", "old:1", "b:3", "old:4"), service.convertFavorites(listOf("a:1", "b:3", "old:2")))

        assertFalse(oldFile.exists())
        assertEquals(listOf("a:1", "old:1", "b:3", "old:4"), service.loadFavoriteIds())
        assertFalse(copy.readText().contains("made-up-pw"))
        val kept = service.loadOldFavorites()
        assertEquals(oldFavoriteHash(GONE), oldFavoriteHash(kept[1]))
        assertEquals(oldFavoriteHash("Four|http://h.example/live/fan/made-up-pw/4.ts"), oldFavoriteHash(kept[4]))
        assertEquals(listOf("", "", ""), listOf(kept[0], kept[2], kept[3]))
    }

    /** cahj B5: a broken favourites file is set aside, and so the kept copy its entries need stays too. */
    @Test
    fun `a broken favourites file does not lose the kept copy`() = runTest {
        oldFile.writeText(oldText)
        service.convertFavorites(listOf("old:0", "old:1"))
        newFile.writeText("[\"old:0\", broken")

        assertEquals(emptyList<String>(), service.loadFavoriteIds())
        service.saveFavoriteIds(listOf("a:9"))
        val fresh = PersistenceService(context, Json { ignoreUnknownKeys = true }, isUpgradeInstall = { false })
        fresh.saveFavoriteIds(listOf("a:8"))

        assertTrue(copy.exists())
        assertEquals(2, fresh.loadOldFavorites().count { it.isNotEmpty() })
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().any { it.name.startsWith("favorite_channels.json.") && it.readText().contains("old:0") })
    }
}
