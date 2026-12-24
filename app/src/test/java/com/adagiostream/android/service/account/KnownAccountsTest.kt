package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-0q85: the storage screen says "Removed account" only from an account list that was read. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class KnownAccountsTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val home = Account("a1", "Home", AccountType.Audiobookshelf("https://books.example", "u", "a", "r"))
    private var readable = true
    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } answers { if (readable) listOf(home) else throw AccountsUnreadableException() }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    private fun manager() = AccountManager(
        persistence, testHttpClient(), mockk(relaxed = true),
        mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        custom, mockk(relaxed = true), { mockk(relaxed = true) },
    )

    @Test
    fun `accounts read give the list`() = runTest {
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf(home), manager.knownAccounts.value)
    }

    @Test
    fun `unreadable accounts give no list, and a later read gives it`() = runTest {
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        assertNull(manager.knownAccounts.value)

        readable = true
        manager.retryUnreadableAccounts()
        assertEquals(listOf(home), manager.knownAccounts.value)
    }
}
