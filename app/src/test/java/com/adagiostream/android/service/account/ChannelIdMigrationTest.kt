package com.adagiostream.android.service.account

import com.adagiostream.android.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Test

/** beads_adagio-fgnl: legacy M3U channel IDs to the login-free ones, as a pure function of the stored keys. */
class ChannelIdMigrationTest {

    private fun channel(account: String, id: String, legacy: String?) =
        Channel(id = "$account:$id", name = "N", streamURL = "http://h/1", group = "G", accountId = account, legacyId = legacy)

    private val legacy1 = "c3e50abc-d4d8-36ec-8bc0-86344c6b30a0"
    private val new1 = "m3u2-7154ef3cf5ff759b277311f540abbf07"

    @Test
    fun `scoped legacy IDs map to scoped new ones, and bare ones when every channel agrees`() {
        val ids = ChannelIdMigration.mapping(
            listOf(
                channel("a", new1, legacy1),
                channel("b", new1, legacy1), // the same playlist on two accounts
                channel("a", "m3u2-x", "L2"),
                channel("b", "m3u2-y", "L2"), // same legacy sent ID, other new one: no bare mapping
                channel("a", "bbc1", null), // a tvg-id channel
            ),
        )
        assertEquals(
            mapOf("a:$legacy1" to "a:$new1", "b:$legacy1" to "b:$new1", legacy1 to new1, "a:L2" to "a:m3u2-x", "b:L2" to "b:m3u2-y"),
            ids,
        )
    }

    @Test
    fun `only mapped keys change, in place, unmapped ones stay`() {
        val ids = mapOf("a:$legacy1" to "a:$new1")
        assertEquals(listOf("x", "a:$new1", "unknown"), ChannelIdMigration.rewrite(listOf("x", "a:$legacy1", "unknown"), ids))
        assertEquals(listOf("x", "unknown"), ChannelIdMigration.rewrite(listOf("x", "unknown"), ids))
    }

    @Test
    fun `a rewritten key already present collapses into the first occurrence, and nothing else goes`() {
        val ids = mapOf("a:L" to "a:N")
        assertEquals(listOf("a:N", "x", "x"), ChannelIdMigration.rewrite(listOf("a:L", "x", "a:N", "x"), ids))
        assertEquals(listOf("a:N", "x"), ChannelIdMigration.rewrite(listOf("a:N", "x", "a:L"), ids))
    }

    @Test
    fun `running it twice changes nothing`() {
        val ids = mapOf("a:$legacy1" to "a:$new1")
        val once = ChannelIdMigration.rewrite(listOf("a:$legacy1", "u"), ids)
        assertEquals(once, ChannelIdMigration.rewrite(once, ids))
    }

    private fun entry(id: String, sent: String, vararg rest: String) =
        (listOf(id, "example.com", "hash", sent, "BBC One") + rest).joinToString("\n")

    @Test
    fun `a favourite gets its new ID and the sent ID in its finder, the rest as it was`() {
        val ids = mapOf("a:$legacy1" to "a:$new1", legacy1 to new1)
        val favorites = listOf(entry("a:$legacy1", legacy1, "gone:1", "!b"), "old:3", "a:5", entry("u:z", "z"))
        assertEquals(
            listOf(entry("a:$new1", new1, "gone:1", "!b"), "old:3", "a:5", entry("u:z", "z")),
            ChannelIdMigration.favorites(favorites, ids),
        )
    }

    @Test
    fun `a gone account's favourite gets the new sent ID, so it is found when the account is added again`() {
        val ids = mapOf("new:$legacy1" to "new:$new1", legacy1 to new1)
        assertEquals(listOf(entry("gone:$legacy1", new1)), ChannelIdMigration.favorites(listOf(entry("gone:$legacy1", legacy1)), ids))
    }

    @Test
    fun `the finder follows its own ID even without a bare mapping`() {
        val ids = mapOf("a:L#2" to "a:N")
        assertEquals(listOf(entry("a:N", "N")), ChannelIdMigration.favorites(listOf(entry("a:L#2", "L#2")), ids))
    }

    @Test
    fun `a favourite whose new ID is there already collapses into the first`() {
        val ids = mapOf("a:L" to "a:N", "L" to "N")
        assertEquals(listOf(entry("a:N", "N"), "x"), ChannelIdMigration.favorites(listOf(entry("a:N", "N"), "x", entry("a:L", "L")), ids))
    }
}
