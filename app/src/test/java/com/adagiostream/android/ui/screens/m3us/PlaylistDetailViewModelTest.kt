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
    fun `typed addresses lose the blanks around them`() {
        val added = mutableListOf<CustomPlaylistEntry>()
        val manager = mockk<CustomPlaylistManager>(relaxed = true) {
            every { playlists } returns MutableStateFlow(emptyList())
            every { addEntry(capture(added), any(), any()) } returns kotlinx.coroutines.CompletableDeferred(true)
        }
        val viewModel = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to "p")), manager, mockk(relaxed = true))
        viewModel.addManualEntry("N", " http://h/a ", " http://h/logo.png\n", "g")
        viewModel.addManualEntry("N", "http://h/a", "  ", "g")
        assertEquals(listOf("http://h/logo.png", null), added.map { it.logoURL })
        assertEquals("http://h/a", added.first().streamURL)
    }
}
