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
        assertEquals(oldText, copy.readText())
        assertEquals(context.noBackupFilesDir, copy.parentFile)
        assertEquals(listOf("One|http://h.example/live/fan/made-up-pw/1.ts", "Gone|http://h.example/live/fan/made-up-pw/9.ts"), service.loadOldFavorites())
        // The export names the one not matched yet as it was stored; Settings leaves out its login.
        assertEquals(listOf("a:1", "Gone|http://h.example/live/fan/made-up-pw/9.ts"), service.loadForExport().favorites)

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
        assertEquals(listOf("Gone|http://h.example/live/fan/made-up-pw/9.ts"), service.pendingOldFavorites())

        service.saveFavoriteIds(listOf("a:1", "a:9"))
        assertEquals(emptyList<String>(), service.pendingOldFavorites())
    }
}
