package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.AccountStorageException
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-8c9: accounts changed while the stored ones are being read, can't be read or can't be saved. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountManagerAccountSafetyTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // Music accounts: no channel list to download.
    private val a = account("a")
    private val b = account("b")
    private var stored = listOf(a, b)
    private var readable = true
    private var writable = true
    private val firstRead = CompletableDeferred<Unit>()
    private val downloads = mockk<com.adagiostream.android.service.download.AudiobookDownloadActions>(relaxed = true)

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } coAnswers {
            val found = stored
            firstRead.await()
            if (!readable) throw AccountsUnreadableException()
            found
        }
        coEvery { saveAccounts(any()) } coAnswers {
            if (!writable) throw AccountStorageException("Not saved")
            stored = firstArg()
        }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    private fun account(id: String) = Account(id, id.uppercase(), AccountType.Subsonic("https://$id.example", "u", "p"))

    private fun manager() = AccountManager(
        persistence, testHttpClient(), mockk(relaxed = true),
        mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        custom, downloads,
    )

    private suspend fun storageError(block: suspend () -> Unit): AccountStorageException? =
        try { block(); null } catch (e: AccountStorageException) { e }

    @Test
    fun `a change during the first read is kept, with the stored accounts`() = runTest {
        val changes = mapOf<String, Pair<suspend (AccountManager) -> Unit, List<Account>>>(
            "add" to Pair({ it.addAccount(account("c")) }, listOf(a, b, account("c"))),
            "edit" to Pair({ it.updateAccount(a.copy(name = "A2")) }, listOf(a.copy(name = "A2"), b)),
            "tokens" to Pair({ it.updateAccountCredentials(a.copy(name = "A2")) }, listOf(a.copy(name = "A2"), b)),
            "toggle" to Pair({ it.toggleAccountEnabled("a") }, listOf(a.copy(isEnabled = false), b)),
            "delete" to Pair({ it.deleteAccount("a") }, listOf(b)),
        )
        for ((name, case) in changes) {
            val gate = CompletableDeferred<Unit>()
            stored = listOf(a, b)
            coEvery { persistence.loadAccounts() } coAnswers { stored.also { gate.await() } }
            val manager = manager()
            // Main is unconfined: the change has gone as far as it can when launch returns.
            val change = launch(mainDispatcherRule.dispatcher) { case.first(manager) }
            gate.complete(Unit)
            change.join()
            manager.awaitInitialLoad()
            assertEquals(name, case.second, manager.accounts.value)
            assertEquals(name, case.second, stored)
        }
    }

    @Test
    fun `accounts that can't be read are never saved over, and are read again at the next try`() = runTest {
        firstRead.complete(Unit)
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        val message = AccountsUnreadableException().message
        assertEquals(message, manager.accountsError.value)
        assertEquals("Live says so too", message, manager.error.value)
        assertTrue(manager.storedAccountsUnreadable())

        assertEquals(message, storageError { manager.addAccount(account("c")) }?.message)
        assertEquals(message, storageError { manager.updateAccount(a) }?.message)
        manager.toggleAccountEnabled("a")
        manager.deleteAccount("a")
        manager.updateAccountCredentials(a) // a token refresh in the background must not crash
        coVerify(exactly = 0) { persistence.saveAccounts(any()) }
        coVerify(exactly = 0) { downloads.deleteAllForAccount(any()) }

        readable = true
        manager.addAccount(account("c"))
        assertEquals(listOf(a, b, account("c")), stored)
        assertEquals(stored, manager.accounts.value)
        assertNull(manager.accountsError.value)
        assertNull(manager.error.value)
    }

    @Test
    fun `reload reads the accounts again`() = runTest {
        firstRead.complete(Unit)
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        readable = true
        manager.loadAllChannels()
        assertEquals(listOf(a, b), manager.accounts.value)
        assertNull(manager.accountsError.value)
        assertNull(manager.error.value)
    }

    @Test
    fun `after delete all data accounts can be added again`() = runTest {
        firstRead.complete(Unit)
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        manager.resetAll()
        assertNull(manager.accountsError.value)
        stored = emptyList()
        manager.addAccount(a)
        assertEquals(listOf(a), stored)
    }

    @Test
    fun `a failed save is reported and the list stays as stored`() = runTest {
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        writable = false

        assertEquals("Not saved", storageError { manager.addAccount(account("c")) }?.message)
        assertEquals("Not saved", storageError { manager.updateAccount(a.copy(name = "A2")) }?.message)
        assertEquals(listOf(a, b), manager.accounts.value)
        manager.toggleAccountEnabled("a")
        assertEquals("Not saved", manager.accountsError.value)
        manager.deleteAccount("a")
        assertEquals("Not saved", manager.accountsError.value)
        assertEquals(listOf(a, b), manager.accounts.value)
        coVerify(exactly = 0) { downloads.deleteAllForAccount(any()) }

        writable = true
        manager.toggleAccountEnabled("a")
        assertNull(manager.accountsError.value)
        assertEquals(stored, manager.accounts.value)
    }
}
