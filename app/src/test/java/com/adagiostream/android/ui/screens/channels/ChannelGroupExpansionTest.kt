package com.adagiostream.android.ui.screens.channels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Collapsible channel-group rules (beads_adagio-59p.4.1, iOS parity:
 * `ChannelListView`): everything collapsed by default, Favorites section
 * first under a NUL-sentinel key, search forces sections open, and the
 * expand-set round-trips through toggles.
 */
class ChannelGroupExpansionTest {

    @Test
    fun `all sections collapsed by default`() {
        assertFalse(isSectionExpanded("Rock", searchQuery = "", expandedKeys = emptySet()))
        assertFalse(isSectionExpanded(FAVORITES_EXPAND_KEY, searchQuery = "", expandedKeys = emptySet()))
    }

    @Test
    fun `stored key renders expanded`() {
        assertTrue(isSectionExpanded("Rock", searchQuery = "", expandedKeys = setOf("Rock")))
        assertFalse(isSectionExpanded("Jazz", searchQuery = "", expandedKeys = setOf("Rock")))
    }

    @Test
    fun `search forces every section expanded regardless of stored state`() {
        assertTrue(isSectionExpanded("Rock", searchQuery = "espn", expandedKeys = emptySet()))
        assertTrue(isSectionExpanded(FAVORITES_EXPAND_KEY, searchQuery = "espn", expandedKeys = emptySet()))
    }

    @Test
    fun `blank (whitespace-only) search does not force expansion`() {
        assertFalse(isSectionExpanded("Rock", searchQuery = "   ", expandedKeys = emptySet()))
    }

    @Test
    fun `favorites sentinel cannot collide with a real group named Favorites`() {
        assertNotEquals("Favorites", FAVORITES_EXPAND_KEY)
        // Expanding the real group must not expand the Favorites section, and vice versa.
        assertFalse(isSectionExpanded(FAVORITES_EXPAND_KEY, searchQuery = "", expandedKeys = setOf("Favorites")))
        assertFalse(isSectionExpanded("Favorites", searchQuery = "", expandedKeys = setOf(FAVORITES_EXPAND_KEY)))
    }

    @Test
    fun `favorites section orders first, ahead of a real Favorites group`() {
        val keys = allSectionKeys(listOf("Favorites", "Rock", "Jazz"))
        assertEquals(listOf(FAVORITES_EXPAND_KEY, "Favorites", "Rock", "Jazz"), keys)
    }

    @Test
    fun `toggle round-trips back to the original set`() {
        val start = setOf("Rock")
        val expanded = toggleExpandKey(start, "Jazz")
        assertEquals(setOf("Rock", "Jazz"), expanded)
        assertEquals(start, toggleExpandKey(expanded, "Jazz"))
    }

    private val failed = "Failed to load Bad: Network error: The request failed."
    private val hidden = EmptyListContent("All Groups Hidden", "Enable groups in Settings → Manage Groups to see channels here.", isTitle = true)
    private val none = "No channels available"
    private val noAccounts = EmptyListContent("No Accounts", "Add an account in Settings → Manage Accounts to get started.", isTitle = true)
    private val noChannels = EmptyListContent("No Channels", "No channels loaded from your accounts.", isTitle = true)

    private fun live(search: String = "", error: String? = null, groups: Int = 0, above: String? = null, accounts: Boolean = true) =
        emptyListContent(search, error, groups, hasPullToRefresh = true, errorShownAbove = above, hasAccounts = accounts)

    private fun guide(search: String = "", error: String? = null, groups: Int = 0) =
        emptyListContent(search, error, groups, hasPullToRefresh = false, errorShownAbove = null)

    @Test
    fun `live empty list covers every case`() {
        assertEquals(EmptyListContent(none), live(search = "x", error = failed, groups = 3)) // search wins
        assertEquals(EmptyListContent(failed, "Pull down to retry"), live(error = failed, groups = 3))
        assertEquals(hidden, live(groups = 3))
        assertEquals(noChannels, live())
        assertEquals(noAccounts, live(accounts = false))
    }

    @Test
    fun `live does not repeat the error line shown above the list`() {
        assertEquals(EmptyListContent(null, "Pull down to retry"), live(error = failed, above = failed))
    }

    @Test
    fun `guide empty list covers every case and offers Retry for a failure`() {
        assertEquals(EmptyListContent(none), guide(search = "x", error = failed, groups = 3))
        assertEquals(EmptyListContent(failed, null, showRetry = true), guide(error = failed, groups = 3))
        assertEquals(hidden, guide(groups = 3))
        assertEquals(EmptyListContent(none), guide())
    }
}
