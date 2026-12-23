package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-m4no: downloads from before aqd3 go to the only Audiobookshelf account, never while there are two. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OwnerlessDownloadsTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private var stored = emptyList<Account>()
    private val downloads = mockk<AudiobookDownloadActions>(relaxed = true)
    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } answers { stored }
        coEvery { saveAccounts(any()) } answers { stored = firstArg() }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }
    private val places = mockk<ABSProgressSyncQueue>(relaxed = true)

    private fun manager() = AccountManager(
        persistence, testHttpClient(), mockk(relaxed = true),
        mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        custom, downloads, { places },
    )

    private fun abs(id: String) = Account(id, id, AccountType.Audiobookshelf("https://$id.example", "u", "a", "r"))
    private fun music(id: String) = Account(id, id, AccountType.Subsonic("https://$id.example", "u", "p"))

    @Test
    fun `at launch the only Audiobookshelf account gets them, other kinds of account don't count`() = runTest {
        stored = listOf(music("m"), abs("abs1").copy(isEnabled = false))
        manager().awaitInitialLoad()
        coVerify(exactly = 1) { downloads.giveOwnerlessTo("abs1") }
    }

    @Test
    fun `with two Audiobookshelf accounts nobody gets them, at launch or after a change`() = runTest {
        stored = listOf(abs("abs1"), abs("abs2"))
        val manager = manager()
        manager.awaitInitialLoad()
        manager.addAccount(music("m"))
        manager.toggleAccountEnabled("abs1")
        coVerify(exactly = 0) { downloads.giveOwnerlessTo(any()) }
    }

    @Test
    fun `with none nobody gets them, and the first one added does`() = runTest {
        stored = listOf(music("m"))
        val manager = manager()
        manager.awaitInitialLoad()
        coVerify(exactly = 0) { downloads.giveOwnerlessTo(any()) }

        manager.addAccount(abs("abs1"))
        coVerify(exactly = 1) { downloads.giveOwnerlessTo("abs1") }

        manager.addAccount(abs("abs2"))
        coVerify(exactly = 0) { downloads.giveOwnerlessTo("abs2") }
    }

    @Test
    fun `a failure to give them never stops an account change`() = runTest {
        coEvery { downloads.giveOwnerlessTo(any()) } throws IllegalStateException("disk")
        stored = emptyList()
        val manager = manager()
        manager.awaitInitialLoad()
        manager.addAccount(abs("abs1"))
        assertEquals(listOf(abs("abs1")), manager.accounts.value)
    }
}
