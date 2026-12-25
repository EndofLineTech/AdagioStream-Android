package com.adagiostream.android.service.player

import com.adagiostream.android.model.Channel
import com.adagiostream.android.service.persistence.LastPlayed
import org.junit.Assert.assertEquals
import org.junit.Test

/** beads_adagio-fgnl: an old channel ID read before the migration still finds its channel (iOS movedIDs). */
class SavedChannelIdTest {
    private val channel = Channel(id = "a:N", name = "BBC One", streamURL = "http://h/1", group = "G", accountId = "a")
    private val ids = mapOf("a:L" to "a:N")
    private fun channelId(saved: String) = ids[saved] ?: saved

    @Test
    fun `the startup stream or station saved under an old ID`() {
        assertEquals(channel, savedChannel("a:L", listOf(channel), ::channelId))
        assertEquals(channel, savedChannel("a:N", listOf(channel), ::channelId))
        assertEquals(null, savedChannel("a:other", listOf(channel), ::channelId))
    }

    @Test
    fun `Auto's cached media IDs, in Favorites too`() {
        assertEquals(channel, requestedChannel("a:L", listOf(channel), ::channelId))
        assertEquals(channel, requestedChannel("${FAVORITE_ITEM_PREFIX}a:L", listOf(channel), ::channelId))
    }

    @Test
    fun `last played, for car and Bluetooth resume`() {
        assertEquals(
            ResumptionPolicy.Plan.ResumeChannel(channel),
            ResumptionPolicy.resolve(LastPlayed.Channel("a:L"), listOf(channel), hasSubsonicApi = false, channelId = ::channelId),
        )
    }
}
