package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/** beads_adagio-8c9: a playlist change that can't be stored is undone and reported, and does not crash. */
class CustomPlaylistManagerSaveTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `a failed save undoes the change and says so until the next one works`() = runTest {
        var stored = listOf(CustomPlaylist(name = "Old"))
        var full = true
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(stored) }
            coEvery { saveCustomPlaylists(any()) } answers {
                if (full) throw IOException("https://u:p@secret.example")
                stored = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence)

        manager.createPlaylist("New")
        assertEquals(listOf("Old"), manager.playlists.value.map { it.name })
        assertEquals("Could not save your playlists.", manager.saveError.value)

        full = false
        manager.createPlaylist("New")
        assertEquals(listOf("Old", "New"), manager.playlists.value.map { it.name })
        assertEquals(stored, manager.playlists.value)
        assertNull(manager.saveError.value)
    }
}
