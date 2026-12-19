package com.adagiostream.android.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** parity-t68.29: the channel row's long-press menu matches iOS (Program Guide, then Add to M3U). */
class ChannelRowMenuTest {

    @Test
    fun `menu lists Program Guide then Add to M3U with iOS wording`() {
        val calls = mutableListOf<String>()
        val menu = channelRowMenu(onShowGuide = { calls += "guide" }, onAddToPlaylist = { calls += "add" })

        assertEquals(listOf("Program Guide", "Add to M3U"), menu.map { it.first })
        menu.forEach { it.second() }
        assertEquals(listOf("guide", "add"), calls)
    }

    @Test
    fun `menu omits actions that are not offered`() {
        assertEquals(listOf("Program Guide"), channelRowMenu(onShowGuide = {}, onAddToPlaylist = null).map { it.first })
        assertEquals(listOf("Add to M3U"), channelRowMenu(onShowGuide = null, onAddToPlaylist = {}).map { it.first })
        assertEquals(emptyList<String>(), channelRowMenu(null, null).map { it.first })
    }
}
