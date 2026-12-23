package com.adagiostream.android.ui.screens.m3us

import androidx.lifecycle.SavedStateHandle
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistDetailViewModelTest {
    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `typed addresses lose the blanks around them`() = kotlinx.coroutines.test.runTest {
        val added = mutableListOf<CustomPlaylistEntry>()
        val manager = mockk<CustomPlaylistManager>(relaxed = true) {
            every { playlists } returns MutableStateFlow(emptyList())
            every { addEntry(capture(added), any(), any()) } returns kotlinx.coroutines.CompletableDeferred<String?>().apply { complete(null) }
        }
        val viewModel = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to "p")), manager, mockk(relaxed = true))
        viewModel.addManualEntry("N", " http://h/a ", " http://h/logo.png\n", "g")
        viewModel.addManualEntry("N", "http://h/a", "  ", "g")
        assertEquals(listOf("http://h/logo.png", null), added.map { it.logoURL })
        assertEquals("http://h/a", added.first().streamURL)
    }

    /** deuc.2: a group or entry change that is not saved is reported on this screen, not only on My M3Us. */
    @Test
    fun `the playlist save error shows here too`() {
        val error = MutableStateFlow<String?>("Could not save your playlists.")
        val manager = mockk<CustomPlaylistManager>(relaxed = true) {
            every { playlists } returns MutableStateFlow(emptyList())
            every { saveError } returns error
        }
        val viewModel = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to "p")), manager, mockk(relaxed = true))
        assertEquals("Could not save your playlists.", viewModel.saveError.value)
    }
}
