package com.adagiostream.android.service.account

import com.adagiostream.android.model.LovedTrack
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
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
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    private val places = mockk<ABSProgressSyncQueue>(relaxed = true)

    private fun manager() = AccountManager(
        persistence, testHttpClient(), mockk(relaxed = true),
        mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        custom, downloads, { places },
    )

    private val signIn = AccountType.Audiobookshelf("https://abs.example", "u", "acc-1", "ref-1")
    private val abs = Account("abs", "ABS", signIn)
    private val newTokens = AudiobookshelfAuth.Tokens("acc-2", "ref-2")
    private fun Account.with(tokens: AudiobookshelfAuth.Tokens) = copy(
        type = (type as AccountType.Audiobookshelf).copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken),
    )

    private suspend fun storageError(block: suspend () -> Unit): AccountStorageException? =
        try { block(); null } catch (e: AccountStorageException) { e }

    @Test
    fun `a change during the first read is kept, with the stored accounts`() = runTest {
        val changes = mapOf<String, Pair<suspend (AccountManager) -> Unit, List<Account>>>(
            "add" to Pair({ it.addAccount(account("c")) }, listOf(a, b, account("c"))),
            "edit" to Pair({ it.updateAccount(a.copy(name = "A2")) }, listOf(a.copy(name = "A2"), b)),
            "tokens" to Pair({ it.updateAccountTokens("abs", signIn, newTokens) }, listOf(a, b, abs.with(newTokens))),
            "toggle" to Pair({ it.toggleAccountEnabled("a") }, listOf(a.copy(isEnabled = false), b)),
            "delete" to Pair({ it.deleteAccount("a") }, listOf(b)),
        )
        for ((name, case) in changes) {
            val gate = CompletableDeferred<Unit>()
            stored = if (name == "tokens") listOf(a, b, abs) else listOf(a, b)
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

    /** parity-t68.58 */
    @Test
    fun `the player forgets an account's stations only once its deletion is stored`() = runTest {
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        val gone = mutableListOf<String?>()
        manager.onChannelsGone = { gone += it }
        writable = false
        manager.deleteAccount("a")
        assertEquals(emptyList<String?>(), gone)
        writable = true
        manager.deleteAccount("a")
        assertEquals(listOf<String?>("a"), gone)
    }

    @Test
    fun `accounts that can't be read are never saved over, and are read again at the next try`() = runTest {
        firstRead.complete(Unit)
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        val message = AccountsUnreadableException().message
        assertEquals(message, manager.accountsError.value)
        assertEquals("Manage Groups says so", message, manager.unreadableAccountsError.value)
        assertEquals("Live says so too", message, manager.error.value)
        assertTrue(manager.storedAccountsUnreadable())

        assertEquals(message, storageError { manager.addAccount(account("c")) }?.message)
        assertEquals(message, storageError { manager.updateAccount(a) }?.message)
        manager.toggleAccountEnabled("a")
        manager.deleteAccount("a")
        manager.updateAccountTokens("abs", signIn, newTokens) // a token refresh in the background must not crash
        coVerify(exactly = 0) { persistence.saveAccounts(any()) }
        coVerify(exactly = 0) { downloads.deleteAllForAccount(any()) }

        readable = true
        manager.addAccount(account("c"))
        assertEquals(listOf(a, b, account("c")), stored)
        assertEquals(stored, manager.accounts.value)
        assertNull(manager.accountsError.value)
        assertNull(manager.unreadableAccountsError.value)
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
        manager.deleteAllData()
        assertNull(manager.accountsError.value)
        assertNull(manager.unreadableAccountsError.value)
        stored = emptyList()
        manager.addAccount(a)
        assertEquals(listOf(a), stored)
    }

    /** parity-t68.67 */
    @Test
    fun `after starting over with accounts only accounts can be added, and nothing else is reset`() = runTest {
        firstRead.complete(Unit)
        readable = false
        coEvery { persistence.startOverWithAccountsOnly() } answers { stored = emptyList(); readable = true }
        val manager = manager()
        manager.awaitInitialLoad()
        manager.startOverWithAccountsOnly()
        assertNull(manager.accountsError.value)
        assertNull(manager.unreadableAccountsError.value)
        assertNull(manager.error.value)
        assertEquals(emptyList<Account>(), manager.accounts.value)
        manager.addAccount(a)
        assertEquals(listOf(a), stored)
        coVerify(exactly = 0) { persistence.deleteAllData() }
        coVerify(exactly = 0) { custom.resetAll() }
        coVerify(exactly = 0) { downloads.deleteAllForAccount(any()) }
    }

    @Test
    fun `starting over that fails is reported and changes nothing`() = runTest {
        firstRead.complete(Unit)
        readable = false
        coEvery { persistence.startOverWithAccountsOnly() } throws AccountStorageException("Not set aside")
        val manager = manager()
        manager.awaitInitialLoad()
        manager.startOverWithAccountsOnly()
        assertEquals("Not set aside", manager.accountsError.value)
        assertTrue(manager.storedAccountsUnreadable())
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
        assertNull("not Manage Groups' business (beads_adagio-kid0)", manager.unreadableAccountsError.value)
        manager.deleteAccount("a")
        assertEquals("Not saved", manager.accountsError.value)
        assertEquals(listOf(a, b), manager.accounts.value)
        coVerify(exactly = 0) { downloads.deleteAllForAccount(any()) }

        writable = true
        manager.toggleAccountEnabled("a")
        assertNull(manager.accountsError.value)
        assertEquals(stored, manager.accounts.value)
    }

    private val x = com.adagiostream.android.model.Channel(id = "x", name = "X", streamURL = "https://s.example/x", group = "G")
    private val song = com.adagiostream.android.model.TrackMetadata(artist = "New", title = "Song")
    private fun saved(artist: String) = LovedTrack(artist = artist, title = "T", channelName = "C", lovedAt = 1)

    @Test
    fun `favorites and saved songs changed during the first read are kept, with the stored ones`() = runTest {
        var favorites = listOf("old")
        var songs = listOf(saved("Old"), saved("Older"))
        coEvery { persistence.loadFavoriteIds() } answers { favorites }
        coEvery { persistence.saveFavoriteIds(any()) } answers { favorites = firstArg() }
        coEvery { persistence.loadLovedTracks() } answers { songs }
        coEvery { persistence.saveLovedTracks(any()) } answers { songs = firstArg() }
        val manager = manager()
        val changes = listOf<suspend () -> Unit>(
            { manager.toggleFavorite(x) }, { manager.toggleLovedTrack(song, "C") }, { manager.removeLovedTrack(0) },
        ).map { launch(mainDispatcherRule.dispatcher) { it() } }
        firstRead.complete(Unit)
        changes.forEach { it.join() }

        assertEquals(2, favorites.size)
        assertEquals("old", favorites.first())
        assertEquals(favorites.toSet(), manager.favoriteKeys.value)
        assertEquals(listOf("Older", "New"), songs.map { it.artist })
        assertEquals(songs, manager.lovedTracks.value)
    }

    @Test
    fun `favorites and saved songs that can't be stored stay as they were`() = runTest {
        val songs = listOf(saved("Old"), saved("Older"))
        coEvery { persistence.loadFavoriteIds() } returns listOf("old")
        coEvery { persistence.loadLovedTracks() } returns songs
        val full = java.io.IOException("https://u:p@secret.example")
        coEvery { persistence.saveFavoriteIds(any()) } throws full
        coEvery { persistence.clearAllFavorites() } throws full
        coEvery { persistence.saveLovedTracks(any()) } throws full
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()

        manager.toggleFavorite(x)
        manager.clearAllFavorites()
        assertEquals(setOf("old"), manager.favoriteKeys.value)
        assertEquals("Could not save your favorites.", manager.error.value)
        manager.toggleLovedTrack(song, "C")
        manager.removeLovedTrack(0)
        manager.reorderLovedTracks(0, 1)
        assertEquals(songs, manager.lovedTracks.value)
        assertEquals("Could not save your loved songs.", manager.error.value)
    }

    // beads_adagio-uhoy: a song saved while a shared stream had its login as its name keeps no copy of that name.
    @Test
    fun `saved songs of an entry renamed for its login get its new name`() = runTest {
        val entry = com.adagiostream.android.model.CustomPlaylistEntry(name = "example.com", streamURL = "http://user:pass@example.com/1.ts")
        val playlists = MutableStateFlow(emptyList<com.adagiostream.android.model.CustomPlaylist>())
        every { custom.playlists } returns playlists
        var songs = listOf(saved("A").copy(channelName = "user:pass@example.com"), saved("B").copy(channelName = "Kitchen Radio"))
        coEvery { persistence.loadLovedTracks() } answers { songs }
        coEvery { persistence.saveLovedTracks(any()) } answers { songs = firstArg() }
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf("user:pass@example.com", "Kitchen Radio"), manager.lovedTracks.value.map { it.channelName })

        // The playlists load after the saved songs.
        playlists.value = listOf(com.adagiostream.android.model.CustomPlaylist(
            name = "Mine", groups = listOf(com.adagiostream.android.model.CustomPlaylistGroup(name = "G", entries = listOf(entry))),
        ))
        assertEquals(listOf("example.com", "Kitchen Radio"), manager.lovedTracks.value.map { it.channelName })
        assertEquals(manager.lovedTracks.value, songs)
        assertEquals(listOf("A", "B"), songs.map { it.artist })
    }

    // Review of uhoy: a password alone is too likely in a channel name ("radio"); a saved song keeps its channel.
    @Test
    fun `a saved song whose channel name holds only an entry's password keeps it`() = runTest {
        val entry = com.adagiostream.android.model.CustomPlaylistEntry(name = "host", streamURL = "http://dj:radio@host/x")
        every { custom.playlists } returns MutableStateFlow(listOf(com.adagiostream.android.model.CustomPlaylist(
            name = "Mine", groups = listOf(com.adagiostream.android.model.CustomPlaylistGroup(name = "G", entries = listOf(entry))),
        )))
        coEvery { persistence.loadLovedTracks() } returns listOf(saved("A").copy(channelName = "BBC Radio 2"))
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf("BBC Radio 2"), manager.lovedTracks.value.map { it.channelName })
        coVerify(exactly = 0) { persistence.saveLovedTracks(any()) }
    }

    @Test
    fun `saved songs holding no entry's login are not saved again`() = runTest {
        val entry = com.adagiostream.android.model.CustomPlaylistEntry(name = "Kitchen Radio", streamURL = "http://user:pass@example.com/1.ts")
        every { custom.playlists } returns MutableStateFlow(listOf(com.adagiostream.android.model.CustomPlaylist(
            name = "Mine", groups = listOf(com.adagiostream.android.model.CustomPlaylistGroup(name = "G", entries = listOf(entry))),
        )))
        coEvery { persistence.loadLovedTracks() } returns listOf(saved("A").copy(channelName = "Kitchen Radio"), saved("B"))
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf("Kitchen Radio", "C"), manager.lovedTracks.value.map { it.channelName })
        coVerify(exactly = 0) { persistence.saveLovedTracks(any()) }
    }

    @Test
    fun `a reset during the first read does not bring the old accounts back`() = runTest {
        coEvery { persistence.loadLovedTracks() } returns listOf(saved("Old"))
        val manager = manager()
        val reset = launch(mainDispatcherRule.dispatcher) { manager.deleteAllData() }
        firstRead.complete(Unit)
        reset.join()
        manager.awaitInitialLoad()
        assertEquals(emptyList<Account>(), manager.accounts.value)
        assertEquals(emptyList<LovedTrack>(), manager.lovedTracks.value)
    }

    @Test
    fun `delete all data while a token refresh is being stored brings nothing back`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        val gate = CompletableDeferred<Unit>()
        coEvery { persistence.saveAccounts(any()) } coAnswers { gate.await(); stored = firstArg() }
        coEvery { persistence.deleteAllData() } answers { stored = emptyList() }
        val manager = manager()
        manager.awaitInitialLoad()
        val refresh = launch(mainDispatcherRule.dispatcher) { manager.updateAccountTokens("abs", signIn, newTokens) }
        val delete = launch(mainDispatcherRule.dispatcher) { manager.deleteAllData() }
        gate.complete(Unit)
        refresh.join()
        delete.join()
        assertEquals(emptyList<Account>(), manager.accounts.value)
        assertEquals(emptyList<Account>(), stored)

        manager.addAccount(b)
        assertEquals(listOf(b), stored)
    }

    /** The refresh waits while [edit] is being stored; returns the accounts after both. */
    private suspend fun kotlinx.coroutines.CoroutineScope.refreshDuring(edit: suspend (AccountManager) -> Unit): List<Account> {
        firstRead.complete(Unit)
        stored = listOf(abs)
        var gate: CompletableDeferred<Unit>? = CompletableDeferred()
        coEvery { persistence.saveAccounts(any()) } coAnswers { gate?.await(); stored = firstArg() }
        val manager = manager()
        manager.awaitInitialLoad()
        val editing = launch(mainDispatcherRule.dispatcher) { edit(manager) }
        val refresh = launch(mainDispatcherRule.dispatcher) { manager.updateAccountTokens("abs", signIn, newTokens) }
        gate?.complete(Unit)
        gate = null
        editing.join()
        refresh.join()
        assertEquals(stored, manager.accounts.value)
        return stored
    }

    /** beads_adagio-ousq */
    @Test
    fun `an edited account's queued book places go with it, once the edit is stored`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        val manager = manager()
        manager.awaitInitialLoad()
        val edited = abs.copy(type = signIn.copy(host = "https://abs.example:8443"))
        writable = false
        storageError { manager.updateAccount(edited) }
        coVerify(exactly = 0) { places.accountEdited(any(), any()) }
        writable = true
        manager.updateAccount(edited)
        coVerify(exactly = 1) { places.accountEdited(abs, edited) }
    }

    /** beads_adagio-y99u: the account edited to another user on the same server. */
    private val otherUser = abs.copy(type = signIn.copy(username = "u2", accessToken = "acc-9", refreshToken = "ref-9"))

    private fun usersOf() {
        every { places.userOf(any()) } answers { if (firstArg<Account>().type == otherUser.type) "name u2" else "name u" }
    }

    /** beads_adagio-y99u */
    @Test
    fun `an edit to another user keeps the downloads' places with the previous user before it is saved`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        usersOf()
        val manager = manager()
        manager.awaitInitialLoad()
        manager.updateAccount(otherUser)
        coVerifyOrder {
            downloads.keepPlacesWith("abs", "name u")
            persistence.saveAccounts(listOf(a, otherUser))
        }
    }

    /** beads_adagio-y99u: a save that fails, or a kill before it, leaves the places kept with the user still signed in. */
    @Test
    fun `an edit to another user that is not saved still leaves the places with the previous user`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        usersOf()
        val manager = manager()
        manager.awaitInitialLoad()
        writable = false
        assertEquals("Not saved", storageError { manager.updateAccount(otherUser) }?.message)
        coVerify(exactly = 1) { downloads.keepPlacesWith("abs", "name u") }
        assertEquals(listOf(a, abs), stored)
    }

    /** beads_adagio-y99u */
    @Test
    fun `an edit whose places can't be kept is not saved`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        usersOf()
        coEvery { downloads.keepPlacesWith(any(), any()) } throws IllegalStateException("disk")
        val manager = manager()
        manager.awaitInitialLoad()
        assertTrue(storageError { manager.updateAccount(otherUser) } != null)
        coVerify(exactly = 0) { persistence.saveAccounts(any()) }
        assertEquals(listOf(a, abs), manager.accounts.value)
    }

    /** beads_adagio-y99u */
    @Test
    fun `an address-only edit by the same user leaves the downloads' places as they are`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        usersOf()
        val manager = manager()
        manager.awaitInitialLoad()
        manager.updateAccount(abs.copy(type = signIn.copy(host = "https://abs.example:8443")))
        manager.updateAccount(a.copy(name = "A2"))
        coVerify(exactly = 0) { downloads.keepPlacesWith(any(), any()) }
    }

    /** beads_adagio-h0fp */
    @Test
    fun `book places move with the edit also when the caller is cancelled`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        val gate = CompletableDeferred<Unit>()
        coEvery { persistence.saveAccounts(any()) } coAnswers { gate.await(); stored = firstArg() }
        val manager = manager()
        manager.awaitInitialLoad()
        val edited = abs.copy(type = signIn.copy(host = "https://abs.example:8443"))
        val editing = launch(mainDispatcherRule.dispatcher) { manager.updateAccount(edited) }
        editing.cancel()
        gate.complete(Unit)
        editing.join()
        coVerify(exactly = 1) { places.accountEdited(abs, edited) }
    }

    /** beads_adagio-h0fp: no other change of the accounts until the places are moved. */
    @Test
    fun `book places move with the edit while the accounts are locked`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(a, abs)
        val toggled = CountDownLatch(1)
        coEvery { persistence.saveAccounts(any()) } coAnswers {
            stored = firstArg()
            if (firstArg<List<Account>>().any { !it.isEnabled }) toggled.countDown()
        }
        val manager = manager()
        manager.awaitInitialLoad()
        val edited = abs.copy(type = signIn.copy(host = "https://abs.example:8443"))
        val moving = CountDownLatch(1)
        val release = CountDownLatch(1)
        coEvery { places.accountEdited(abs, edited) } answers { moving.countDown(); release.await(5, TimeUnit.SECONDS) }
        val editing = launch(Dispatchers.Default) { manager.updateAccount(edited) }
        assertTrue(moving.await(5, TimeUnit.SECONDS))
        val other = launch(Dispatchers.Default) { manager.toggleAccountEnabled("a") }
        assertFalse("stored while the places move", toggled.await(500, TimeUnit.MILLISECONDS))
        release.countDown()
        editing.join()
        other.join()
        assertTrue(toggled.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a token refresh keeps an account turned off meanwhile`() = runTest {
        assertEquals(listOf(abs.with(newTokens).copy(isEnabled = false)), refreshDuring { it.toggleAccountEnabled("abs") })
    }

    @Test
    fun `a token refresh keeps another server set meanwhile`() = runTest {
        val edited = abs.copy(type = signIn.copy(host = "https://new.example"))
        assertEquals(listOf(edited), refreshDuring { it.updateAccount(edited) })
    }

    @Test
    fun `a token refresh of the old sign-in keeps a new one set meanwhile`() = runTest {
        val edited = abs.with(AudiobookshelfAuth.Tokens("other-acc", "other-ref"))
        assertEquals(listOf(edited), refreshDuring { it.updateAccount(edited) })
    }

    @Test
    fun `a token refresh does not bring back an account deleted meanwhile`() = runTest {
        assertEquals(emptyList<Account>(), refreshDuring { it.deleteAccount("abs") })
    }

    @Test
    fun `every refresh of the same sign-in is stored, also after one that failed`() = runTest {
        firstRead.complete(Unit)
        stored = listOf(abs)
        val manager = manager()
        manager.awaitInitialLoad()
        writable = false
        manager.updateAccountTokens("abs", signIn, newTokens)
        assertEquals(listOf(abs), stored)
        writable = true
        for (n in 3..4) {
            val tokens = AudiobookshelfAuth.Tokens("acc-$n", "ref-$n")
            manager.updateAccountTokens("abs", signIn, tokens) // signIn: what that session started with
            assertEquals(listOf(abs.with(tokens)), stored)
        }
    }

    @Test
    fun `back in the foreground unreadable accounts are read again`() = runTest {
        firstRead.complete(Unit)
        readable = false
        val manager = manager()
        manager.awaitInitialLoad()
        readable = true
        manager.retryUnreadableAccounts()
        assertEquals(listOf(a, b), manager.accounts.value)
        assertNull(manager.accountsError.value)

        manager.retryUnreadableAccounts() // nothing to do: no reload on every return to the app
        coVerify(exactly = 1) { persistence.loadSettingsResult() }
        assertEquals(listOf(a, b), manager.accounts.value)
    }

    @Test
    fun `favorites and saved songs that can't be read for a moment are never replaced`() = runTest {
        var favorites = listOf("old")
        var songs = listOf(saved("Old"))
        var busy = true
        coEvery { persistence.loadFavoriteIds() } answers { if (busy) throw java.io.IOException("busy"); favorites }
        coEvery { persistence.saveFavoriteIds(any()) } answers { favorites = firstArg() }
        coEvery { persistence.clearAllFavorites() } answers { favorites = emptyList() }
        coEvery { persistence.loadLovedTracks() } answers { if (busy) throw java.io.IOException("busy"); songs }
        coEvery { persistence.saveLovedTracks(any()) } answers { songs = firstArg() }
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(stored, manager.accounts.value)

        manager.toggleFavorite(x)
        manager.clearAllFavorites()
        // beads_adagio-g9c: with the way out, as for accounts.
        assertEquals(
            "Your favorites can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.",
            manager.error.value,
        )
        manager.toggleLovedTrack(song, "C")
        assertEquals(
            "Your loved songs can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.",
            manager.error.value,
        )
        assertEquals(listOf("old"), favorites)
        assertEquals(listOf("Old"), songs.map { it.artist })

        // Readable again: the next try shows the stored lists, and is refused as it was made on an empty one.
        busy = false
        manager.clearAllFavorites()
        assertEquals(setOf("old"), manager.favoriteKeys.value)
        assertEquals(listOf("old"), favorites)
        manager.toggleFavorite(x)
        assertEquals(2, favorites.size)
        manager.toggleLovedTrack(song, "C")
        assertEquals(listOf("Old", "New"), songs.map { it.artist })
        assertEquals(songs, manager.lovedTracks.value)
    }

    @Test
    fun `reload reads favorites and saved songs that could not be read`() = runTest {
        coEvery { persistence.loadFavoriteIds() } throws java.io.IOException("busy")
        coEvery { persistence.loadLovedTracks() } throws java.io.IOException("busy")
        firstRead.complete(Unit)
        val manager = manager()
        manager.awaitInitialLoad()
        coEvery { persistence.loadFavoriteIds() } returns listOf("old")
        coEvery { persistence.loadLovedTracks() } returns listOf(saved("Old"))
        manager.loadAllChannels()
        assertEquals(setOf("old"), manager.favoriteKeys.value)
        assertEquals(listOf(saved("Old")), manager.lovedTracks.value)
    }
}
