package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.persistence.favoriteId
import com.adagiostream.android.service.persistence.keptOldFavorite
import com.adagiostream.android.service.persistence.oldFavoriteIndex
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** beads_adagio-bxtw: favourites are stored by account and channel, not by `name|stream address`. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class FavoritesByAccountTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // Made-up logins only.
    private val user = "fan"
    private val password = "made-up-pw"

    /** The favourites files, as PersistenceService keeps them. */
    private var needsConversion = true
    private var stored = listOf<String>()
    private var keptCopy = listOf<String>()
    private var accounts = listOf<Account>()
    private var accountsReadable = true

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } answers {
            if (!accountsReadable) throw AccountsUnreadableException()
            accounts
        }
        coEvery { favoritesNeedConversion() } answers { needsConversion }
        coEvery { loadFavoriteIds() } answers { stored }
        coEvery { saveFavoriteIds(any()) } answers { stored = firstArg() }
        coEvery { loadOldFavorites() } answers { keptCopy }
        coEvery { pendingOldFavorites() } answers {
            if (needsConversion) stored else stored.mapNotNull { id -> oldFavoriteIndex(id)?.let(keptCopy::getOrNull) }
        }
        coEvery { convertFavorites(any()) } answers {
            keptCopy = stored
            stored = firstArg()
            needsConversion = false
            stored
        }
    }
    private val playlists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    /** Playlists that could not load hold the conversion back, as it matches their entries too. */
    private val playlistsError = MutableStateFlow<String?>(null)
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns this@FavoritesByAccountTest.playlists
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns playlistsError
    }

    private lateinit var server: MockWebServer
    private lateinit var slowServer: MockWebServer
    /** Released to let [slowServer] answer; [slowServer] fails when [slowFails]. */
    private val slowGate = CountDownLatch(1)
    private val slowAsked = CountDownLatch(1)
    @Volatile private var slowFails = false

    private fun dispatcher(slow: Boolean = false) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (slow) {
                slowAsked.countDown()
                slowGate.await(10, TimeUnit.SECONDS)
                if (slowFails) return MockResponse.Builder().code(500).build()
            }
            // An account whose server is down.
            if (request.url.encodedPath.startsWith("/down/")) return MockResponse.Builder().code(500).build()
            // An account whose server answers no channels (an outage that reads as none).
            if (request.url.encodedPath.startsWith("/empty/") && request.url.queryParameter("action") != null) {
                return MockResponse.Builder().code(200).body("[]").build()
            }
            return when (request.url.queryParameter("action")) {
                "get_live_streams" -> MockResponse.Builder().code(200).body(
                    """[{"stream_id":1,"name":"One","category_id":"1"},{"stream_id":2,"name":"Two","category_id":"1"}]""",
                ).build()
                "get_live_categories" -> MockResponse.Builder().code(200).body("""[{"category_id":"1","category_name":"News"}]""").build()
                null -> MockResponse.Builder().code(200).body(
                    """{"user_info":{"username":"$user","status":"Active","allowed_output_formats":["ts"]}}""",
                ).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { dispatcher = dispatcher(); start() }
        slowServer = MockWebServer().apply { dispatcher = dispatcher(slow = true); start() }
    }

    @After
    fun tearDown() {
        slowGate.countDown()
        server.close()
        slowServer.close()
    }

    private fun host(on: MockWebServer = server) = on.url("/").toString().trimEnd('/')
    private fun xtream(id: String, pass: String = password, on: MockWebServer = server, login: String = user) =
        Account(id, id.uppercase(), AccountType.XtreamCodes(host(on), login, pass))
    private fun address(stream: Int) = "${host()}/live/$user/$password/$stream.ts"
    private fun oldKey(name: String, stream: Int) = "$name|${address(stream)}"

    private fun manager() = AccountManager(
        persistenceService = persistence,
        client = OkHttpClient(),
        sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
        espnScoreService = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        customPlaylistManager = custom,
        audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
        bookPlaces = { mockk(relaxed = true) },
    )

    private fun AccountManager.favoriteIds() = channels.value.filter { it.isFavorite }.map { it.id }.toSet()
    private fun assertNoLogin(entries: List<String>) =
        entries.forEach { assertFalse(it, it.contains(password) || it.contains("/$user/")) }

    @Test
    fun `the old file becomes channel IDs, in its order, without a login`() = runTest {
        accounts = listOf(xtream("a"))
        val mine = CustomPlaylistEntry(id = "c1", name = "Mine", streamURL = "https://radio.example/mine")
        playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(mine)))))
        stored = listOf(oldKey("Two", 2), "Mine|https://radio.example/mine", oldKey("One", 1))

        val manager = manager()
        manager.awaitInitialLoad()

        assertFalse(needsConversion)
        assertEquals(listOf("a:2", "c1", "a:1"), stored.map(::favoriteId))
        assertEquals(listOf(oldKey("Two", 2), "Mine|https://radio.example/mine", oldKey("One", 1)), keptCopy)
        assertNoLogin(stored)
        assertEquals(setOf("a:1", "a:2"), manager.favoriteIds())
        assertEquals(listOf(0, 2), listOf("a:2", "a:1").map { id -> manager.favoriteIndexOf(manager.channels.value.single { it.id == id }) })
    }

    @Test
    fun `nothing is converted while an account is loading or the accounts can't be read`() = runTest {
        accounts = listOf(xtream("a"), xtream("b", on = slowServer))
        stored = listOf(oldKey("One", 1))
        val manager = manager()
        assertTrue(slowAsked.await(10, TimeUnit.SECONDS))
        coVerify(exactly = 0) { persistence.convertFavorites(any()) }
        slowGate.countDown()
        manager.awaitInitialLoad()
        assertEquals(listOf("a:1"), stored.map(::favoriteId))

        // Stored accounts that can't be read at launch: not either.
        needsConversion = true
        stored = listOf(oldKey("One", 1))
        accountsReadable = false
        val later = manager()
        later.awaitInitialLoad()
        assertTrue(needsConversion)
        assertEquals(listOf(oldKey("One", 1)), stored)

        // Once they can, every account loads and the favourites are converted.
        accountsReadable = true
        later.loadAllChannels()
        assertEquals(listOf("a:1"), stored.map(::favoriteId))
    }

    /** cahj item 3: an account that keeps failing, even one that is off, no longer keeps logins in the favourites. */
    @Test
    fun `an account that keeps failing does not stop the conversion`() = runTest {
        slowFails = true
        slowGate.countDown()
        val down = Account("d", "D", AccountType.XtreamCodes("${host()}/down", "other", "other-made-up-pw"), isEnabled = false)
        accounts = listOf(xtream("a"), xtream("b", on = slowServer), down)
        stored = listOf(oldKey("One", 1), "Gone|http://elsewhere.example/live/$user/$password/7.ts")
        val manager = manager()
        manager.awaitInitialLoad()

        assertFalse(needsConversion)
        assertEquals(listOf("a:1", "old:1"), stored.map(::favoriteId))
        assertNoLogin(stored)
        assertEquals(setOf("a:1"), manager.favoriteIds())
    }

    /** cahj item 3: never a guess between accounts, also when one of them could not load. */
    @Test
    fun `a favourite a failing account with the same login may have stays hidden until it loads`() = runTest {
        val twin = Account("t", "T", AccountType.XtreamCodes("${host()}/down", user, password))
        accounts = listOf(xtream("a"), twin)
        stored = listOf(oldKey("One", 1))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf("old:0"), stored)
        assertNoLogin(stored)

        manager.deleteAccount("t")
        assertEquals(listOf("a:1"), stored.map(::favoriteId))
    }

    @Test
    fun `a favourite two accounts share is kept hidden, and converted when one account is left`() = runTest {
        accounts = listOf(xtream("a"), xtream("b"))
        stored = listOf(oldKey("Two", 2), oldKey("One", 1))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf("old:0", "old:1"), stored)
        assertEquals(listOf(oldKey("Two", 2), oldKey("One", 1)), keptCopy)
        assertEquals(emptySet<String>(), manager.favoriteIds())

        manager.deleteAccount("b")

        assertEquals(listOf("a:2", "a:1"), stored.map(::favoriteId))
        assertEquals(setOf("a:1", "a:2"), manager.favoriteIds())
    }

    @Test
    fun `a password change keeps the favourites`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        stored = listOf("a:1")
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(setOf("a:1"), manager.favoriteIds())

        manager.updateAccount(xtream("a", pass = "another-made-up-pw"))

        assertEquals(setOf("a:1"), manager.favoriteIds())
        assertEquals(listOf("a:1"), stored)
    }

    @Test
    fun `identical accounts each have their own favourites`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"), xtream("b"))
        val manager = manager()
        manager.awaitInitialLoad()

        manager.toggleFavorite(manager.channels.value.single { it.id == "b:1" })

        assertEquals(listOf("b:1"), stored.map(::favoriteId))
        assertEquals(setOf("b:1"), manager.favoriteIds())
    }

    @Test
    fun `reordering moves only the favourites shown, hidden ones keep their place`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        stored = listOf("a:1", "old:0", "a:2")
        val manager = manager()
        manager.awaitInitialLoad()

        manager.reorderFavorites(listOf("a:1", "a:2"), 0, 1)

        assertEquals(listOf("a:2", "old:0", "a:1"), stored)
    }

    private fun channel(id: String, name: String, url: String, accountId: String?) =
        Channel(id = id, name = name, streamURL = url, group = "G", accountId = accountId)

    @Test
    fun `matching old keys`() {
        val old = listOf("One|http://h/live/fan/p@ss/1.ts", "Gone|http://h/x", "Twice|http://h/t", "100% Hits|http://h/live/fan/p@ss/3.ts")
        val channels = listOf(
            // Logins are encoded in Xtream addresses now.
            channel("a:1", "One", "http://h/live/fan/p%40ss/1.ts", "a"),
            // One account listing the same station in two groups: both were favourites.
            channel("a:t", "Twice", "http://h/t", "a"),
            channel("a:t#2", "Twice", "http://h/t", "a"),
            // A copy in the user's own playlist was a favourite too.
            channel("c1", "Twice", "http://h/t", null),
            // Only the address is decoded: "100% Hits" is no escape.
            channel("a:3", "100% Hits", "http://h/live/fan/p%40ss/3.ts", "a"),
        )
        assertEquals(
            listOf("a:1", "old:1", "a:t", "a:t#2", "c1", "a:3", "z:9"),
            AccountManager.matchOldFavorites(listOf("old:0", "old:1", "old:2", "old:3", "z:9"), old, channels).map(::favoriteId),
        )
    }

    /** kk7y: a copy's own key goes to its channel only, and never when another account's channel has it too. */
    @Test
    fun `matching a copy's own old key`() {
        val old = listOf("Mine|http://h/1.ts", "Both|http://h/2.ts")
        val channels = listOf(
            channel("a:1", "One", "http://h/1.ts", "a"),
            channel("a:2", "Two", "http://h/2.ts", "a"),
            channel("b:2", "Both", "http://h/2.ts", "b"),
        )
        val copyKeys = mapOf("a:1" to setOf("Mine|http://h/1.ts"), "a:2" to setOf("Both|http://h/2.ts"))
        assertEquals(
            listOf("a:1", "old:1"),
            AccountManager.matchOldFavorites(listOf("old:0", "old:1"), old, channels, copyKeys = copyKeys).map(::favoriteId),
        )
    }

    /** F1: a device transfer keeps the favourites file, not the accounts, which are added again with new IDs. */
    @Test
    fun `favourites come back when the same account is added again with a new ID`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        val oldPhone = manager()
        oldPhone.awaitInitialLoad()
        oldPhone.toggleFavorite(oldPhone.channels.value.single { it.id == "a:2" })
        assertNoLogin(stored)

        accounts = listOf(xtream("z"))
        val newPhone = manager()
        newPhone.awaitInitialLoad()

        assertEquals(setOf("z:2"), newPhone.favoriteIds())
        assertEquals(listOf("z:2"), stored.map(::favoriteId))
        assertNoLogin(stored)
    }

    @Test
    fun `a favourite of an account that is gone is not guessed between two accounts that have it`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        val oldPhone = manager()
        oldPhone.awaitInitialLoad()
        oldPhone.toggleFavorite(oldPhone.channels.value.single { it.id == "a:2" })
        val saved = stored

        accounts = listOf(xtream("y"), xtream("z"))
        val newPhone = manager()
        newPhone.awaitInitialLoad()

        assertEquals(emptySet<String>(), newPhone.favoriteIds())
        assertEquals(saved, stored)
    }

    private fun copyOf(id: String, name: String, stream: Int) =
        CustomPlaylistEntry(id = "copy", name = name, streamURL = address(stream), sourceChannelID = id)

    /** F3: as before, a copy in the user's playlist and its channel are one favourite. */
    @Test
    fun `a playlist copy is the same favourite as its channel`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(copyOf("a:1", "One", 1))))))
        val manager = manager()
        manager.awaitInitialLoad()
        val copy = playlists.value.single().groups.single().entries.single().asChannel("G")

        manager.toggleFavorite(copy)
        assertEquals(listOf("a:1"), stored.map(::favoriteId))
        assertEquals(setOf("a:1"), manager.favoriteIds())
        assertEquals(manager.favoriteKey(manager.channels.value.single { it.id == "a:1" }), manager.favoriteKey(copy))

        manager.toggleFavorite(copy)
        assertEquals(emptyList<String>(), stored)
    }

    @Test
    fun `an old favourite of a channel and its playlist copy becomes one`() = runTest {
        accounts = listOf(xtream("a"))
        playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(copyOf("a:1", "One", 1))))))
        stored = listOf(oldKey("One", 1))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf("a:1"), stored.map(::favoriteId))
    }

    /**
     * kk7y: before bxtw a copy's favourite was its own `name|stream address` (entry.asChannel), so a copy named
     * apart from its channel had a key of its own. Since bxtw a copy shows its channel's favourite, so it goes there.
     */
    @Test
    fun `an old favourite of a playlist copy with its own name goes to its channel`() = runTest {
        for (converted in listOf(false, true)) {
            needsConversion = !converted
            stored = if (converted) listOf("old:0") else listOf(oldKey("My One", 1))
            keptCopy = if (converted) listOf(oldKey("My One", 1)) else emptyList()
            accounts = listOf(xtream("a"))
            playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(copyOf("a:1", "My One", 1))))))
            val manager = manager()
            manager.awaitInitialLoad()
            val copy = playlists.value.single().groups.single().entries.single().asChannel("G")

            assertEquals("converted=$converted", listOf("a:1"), stored.map(::favoriteId))
            assertTrue(manager.favoriteKey(copy) in manager.favoriteKeys.value)
            assertNoLogin(stored)
        }
    }

    /** kk7y with ey3n: a copy named for its login keeps that name until its own old favourite is matched. */
    @Test
    fun `an old favourite of a copy renamed for its login goes to its channel, then the copy is renamed`() = runTest {
        val url = address(1)
        stored = listOf("$url|$url")
        accounts = listOf(xtream("a"))
        val onDisk = mutableListOf(inPlaylist(CustomPlaylistEntry(id = "c1", name = url, streamURL = url, sourceChannelID = "a:1")))
        val playlists = realPlaylists(onDisk)
        val manager = managerWith(playlists)
        manager.awaitInitialLoad()

        assertEquals(listOf("a:1"), stored.map(::favoriteId))
        assertEquals(setOf("c1"), manager.starred(playlists))

        val next = realPlaylists(onDisk)
        val nextManager = managerWith(next)
        nextManager.awaitInitialLoad()
        assertTrue(onDisk.last().single().groups.single().entries.single().name != url)
        assertEquals(setOf("c1"), nextManager.starred(next))
        assertNoLogin(stored)
    }

    /** B2: before the conversion, the old keys hold the login as typed; the addresses now encode it. */
    @Test
    fun `old favourites show before the conversion, also with a login the address encodes`() = runTest {
        accounts = listOf(xtream("a", pass = "made up@pw"))
        playlistsError.value = "not loaded"
        stored = listOf("One|${host()}/live/$user/made up@pw/1.ts")
        val manager = manager()
        manager.awaitInitialLoad()

        assertTrue(needsConversion)
        assertEquals(setOf("a:1"), manager.favoriteIds())
    }

    private suspend fun favouriteOnOldPhone(account: Account, vararg ids: String) {
        accounts = listOf(account)
        val oldPhone = manager()
        oldPhone.awaitInitialLoad()
        ids.forEach { id -> oldPhone.toggleFavorite(oldPhone.channels.value.single { it.id == id }) }
    }

    /** parity-0l4 (beads_adagio-a3ev): an account that is off is not loaded; its favourites stay saved and come back. */
    @Test
    fun `the favourites of an account that is off stay saved and come back when it is on`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("a"))
        val manager = manager()
        manager.awaitInitialLoad()
        manager.toggleFavorite(manager.channels.value.single { it.id == "a:1" })
        val saved = stored

        manager.toggleAccountEnabled("a")
        assertEquals(emptyList<Channel>(), manager.channels.value)
        assertEquals(saved, stored)

        manager.toggleAccountEnabled("a")
        assertEquals(setOf("a:1"), manager.favoriteIds())
        assertEquals(saved, stored)
    }

    /**
     * a3ev review: a playlist copy starred while its account is off, so not loaded, still gets what finds it again
     * (the copy's name and address), so it is matched after a delete and re-add and exported by name.
     */
    @Test
    fun `a playlist copy starred while its account is off keeps what finds it again`() = runTest {
        needsConversion = false
        playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(copyOf("a:1", "One", 1))))))
        val copy = playlists.value.single().groups.single().entries.single().asChannel("G")
        accounts = listOf(xtream("a").copy(isEnabled = false))
        val manager = manager()
        manager.awaitInitialLoad()

        manager.toggleFavorite(copy)
        val entry = stored.single()
        assertEquals("a:1", favoriteId(entry))
        assertEquals("One", entry.split('\n')[4])
        assertNoLogin(stored)

        manager.toggleAccountEnabled("a")
        assertEquals(setOf("a:1"), manager.favoriteIds())
        assertEquals(listOf(entry), stored)

        // Deleted and added again: it comes back.
        manager.deleteAccount("a")
        manager.addAccount(xtream("z"))
        assertEquals(setOf("z:1"), manager.favoriteIds())

        // Un-starred from the copy: gone, look-alikes too.
        manager.toggleFavorite(copy)
        assertEquals(emptyList<String>(), stored)
    }

    /** a3ev, as for one that failed (cahj): no guess while an account that is off, so not loaded, may have the channel. */
    @Test
    fun `a re-added favourite waits for an account that is off and may have it`() = runTest {
        favouriteOnOldPhone(xtream("a"), "a:1")
        accounts = listOf(xtream("z"), xtream("y").copy(isEnabled = false))
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(emptySet<String>(), manager.favoriteIds())
        assertEquals(listOf("a:1"), stored.map(::favoriteId))

        manager.deleteAccount("y")
        assertEquals(setOf("z:1"), manager.favoriteIds())
    }

    /** (a): two logins on one server keep their own favourites through a device transfer. */
    @Test
    fun `a re-added login takes back only its own favourites`() = runTest {
        favouriteOnOldPhone(xtream("a", login = "u1"), "a:1")
        favouriteOnOldPhone(xtream("b", login = "u2"), "b:2")
        assertEquals(listOf("a:1", "b:2"), stored.map(::favoriteId))
        for (login in listOf("u1", "u2")) assertFalse(stored.joinToString().contains(login))

        accounts = listOf(xtream("z", login = "u2"))
        val newPhone = manager()
        newPhone.awaitInitialLoad()
        assertEquals(setOf("z:2"), newPhone.favoriteIds())
        assertEquals(listOf("a:1", "z:2"), stored.map(::favoriteId))

        newPhone.addAccount(xtream("y", login = "u1"))
        assertEquals(setOf("y:1", "z:2"), newPhone.favoriteIds())
        assertEquals(listOf("y:1", "z:2"), stored.map(::favoriteId))
    }

    /** (b): a hidden favourite that would come back to a channel the user removed goes with it. */
    @Test
    fun `a removed favourite does not come back from a hidden one`() = runTest {
        favouriteOnOldPhone(xtream("a"), "a:1")
        // The same account added again, while the playlists could not load: nothing is matched again yet.
        accounts = listOf(xtream("z"))
        playlistsError.value = "not loaded"
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(emptySet<String>(), manager.favoriteIds())

        val channel = manager.channels.value.single { it.id == "z:1" }
        manager.toggleFavorite(channel)
        manager.toggleFavorite(channel)
        playlistsError.value = null
        manager.loadAllChannels()

        assertEquals(emptySet<String>(), manager.favoriteIds())
        assertEquals(emptyList<String>(), stored)
    }

    @Test
    fun `a removed favourite does not come back from an old one not matched yet`() = runTest {
        accounts = listOf(xtream("a"), xtream("b"))
        stored = listOf(oldKey("One", 1))
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf("old:0"), stored)

        val channel = manager.channels.value.single { it.id == "a:1" }
        manager.toggleFavorite(channel)
        manager.toggleFavorite(channel)
        manager.deleteAccount("b")

        assertEquals(emptySet<String>(), manager.favoriteIds())
        assertEquals(emptyList<String>(), stored)
    }

    @Test
    fun `a removed favourite does not come back from an old one of the channel before it was renamed`() = runTest {
        accounts = listOf(xtream("a"), xtream("b"))
        stored = listOf(oldKey("Old name", 1))
        val manager = manager()
        manager.awaitInitialLoad()
        assertEquals(listOf("old:0"), stored)

        val channel = manager.channels.value.single { it.id == "a:1" }
        manager.toggleFavorite(channel)
        manager.toggleFavorite(channel)
        manager.deleteAccount("b")

        assertEquals(emptySet<String>(), manager.favoriteIds())
        assertEquals(emptyList<String>(), stored)
    }

    @Test
    fun `an old favourite of a channel renamed since is converted`() = runTest {
        accounts = listOf(xtream("a"))
        stored = listOf(oldKey("Old name", 1))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf("a:1"), stored.map(::favoriteId))
        assertEquals(setOf("a:1"), manager.favoriteIds())
    }

    /** (c): a playlist copy still names the old account's channel; it follows its favourite there. */
    @Test
    fun `a playlist copy keeps its star when its account is added again`() = runTest {
        playlists.value = listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(copyOf("a:1", "One", 1))))))
        val copy = playlists.value.single().groups.single().entries.single().asChannel("G")
        accounts = listOf(xtream("a"))
        val oldPhone = manager()
        oldPhone.awaitInitialLoad()
        oldPhone.toggleFavorite(copy)

        accounts = listOf(xtream("z"))
        val newPhone = manager()
        newPhone.awaitInitialLoad()

        assertEquals(setOf("z:1"), newPhone.favoriteIds())
        assertEquals("z:1", newPhone.favoriteKey(copy))
        assertTrue(newPhone.groupsWithCustom.value.flatMap { it.channels }.single { it.id == "copy" }.isFavorite)
        newPhone.toggleFavorite(copy)
        assertEquals(emptyList<String>(), stored)
        assertEquals(1, playlists.value.single().groups.single().entries.size)
    }

    /** (d): an old key holds the login as typed, which can look like an escape ("a%41"). */
    @Test
    fun `old favourites of a login with a percent sign show, and toggle, before the conversion`() = runTest {
        accounts = listOf(xtream("a", pass = "a%41"))
        playlistsError.value = "not loaded"
        val typed = "One|${host()}/live/$user/a%41/1.ts"
        stored = listOf(typed)
        val manager = manager()
        manager.awaitInitialLoad()
        assertTrue(needsConversion)
        assertEquals(setOf("a:1"), manager.favoriteIds())

        val two = manager.channels.value.single { it.id == "a:2" }
        manager.toggleFavorite(two)
        assertEquals(setOf("a:1", "a:2"), manager.favoriteIds())
        manager.toggleFavorite(two)
        assertEquals(setOf("a:1"), manager.favoriteIds())
        assertEquals(listOf(typed), stored)

        manager.toggleFavorite(manager.channels.value.single { it.id == "a:1" })
        assertEquals(emptyList<String>(), stored)
    }

    @Test
    fun `an old key with a percent sign is matched as typed`() {
        val channels = listOf(channel("a:1", "One", "http://h/live/fan/a%2541/1.ts", "a"), channel("a:2", "Two", "http://h/live/fan/aA/2.ts", "a"))
        assertEquals(
            listOf("a:1", "old:1"),
            AccountManager.matchOldFavorites(listOf("old:0", "old:1"), listOf("One|http://h/live/fan/a%41/1.ts", "Two|http://h/live/fan/a%41/2.ts"), channels)
                .map(::favoriteId),
        )
    }

    /**
     * ubwe: a channel the provider renamed since it was starred is found by its address alone, as stored or kept
     * hashed, when one channel of one account has it. Never between accounts, nor two channels, nor while unsure.
     */
    @Test
    fun `an old favourite of a renamed channel is matched by its address`() {
        val old = listOf("Old One|http://h/live/fan/pw/1.ts", "Old Two|http://h/2.ts", "Old Three|http://h/3.ts", "Old Four|http://h/4.ts")
        val channels = listOf(
            channel("a:1", "One", "http://h/live/fan/pw/1.ts", "a"),
            channel("a:2", "Two", "http://h/2.ts", "a"),
            channel("b:2", "Two", "http://h/2.ts", "b"),
            channel("a:3", "Three", "http://h/3.ts", "a"),
            channel("a:3#2", "Three again", "http://h/3.ts", "a"),
            channel("a:4", "Four", "http://h/4.ts", "a"),
        )
        val ids = listOf("old:0", "old:1", "old:2", "old:3")
        val expected = listOf("a:1", "old:1", "old:2", "a:4")
        assertEquals(expected, AccountManager.matchOldFavorites(ids, old, channels).map(::favoriteId))
        assertEquals(expected, AccountManager.matchOldFavorites(ids, old.map(::keptOldFavorite), channels).map(::favoriteId))
        assertEquals(listOf("a:1", "old:1", "old:2", "old:3"),
            AccountManager.matchOldFavorites(ids, old, channels, unsure = { it.id == "a:4" }).map(::favoriteId))
    }

    /** ubwe: the provider moved the stream IDs (ESPN from 5 to 6, FOX now at 5): FOX is not starred for ESPN. */
    @Test
    fun `an old favourite whose name its account still has is not matched by its address`() {
        val old = listOf("ESPN|http://h/live/fan/pw/5.ts")
        val channels = listOf(channel("a:5", "FOX", "http://h/live/fan/pw/5.ts", "a"), channel("a:6", "ESPN", "http://h/live/fan/pw/6.ts", "a"))
        assertEquals(listOf("old:0"), AccountManager.matchOldFavorites(listOf("old:0"), old, channels))
        assertEquals(listOf("old:0"), AccountManager.matchOldFavorites(listOf("old:0"), old.map(::keptOldFavorite), channels))
    }

    /** ubwe: a copy hashed before ubwe has no address hash, so a renamed channel's stays hidden. */
    @Test
    fun `an old favourite kept before the address hash is not matched by its address`() {
        val kept = keptOldFavorite("Old One|http://h/1.ts").let { it.substringBefore(' ') + "\n" + it.substringAfter('\n') }
        assertEquals(listOf("old:0"), AccountManager.matchOldFavorites(listOf("old:0"), listOf(kept), listOf(channel("a:1", "One", "http://h/1.ts", "a"))))
    }

    /** cahj item 3: an account that is gone is not matched again to a channel a failing account may have too. */
    @Test
    fun `matching again waits for an account that failed and may have the channel`() {
        val entry = "gone:1\nh\nhash\n1\nOne"
        val channels = listOf(channel("z:1", "One", "http://h/1", "z"))
        val finder: (Channel) -> String? = { "h\nhash\n1\nOne" }
        assertEquals(listOf("z:1"), AccountManager.rematchFavorites(listOf(entry), setOf("z"), channels, finder).map(::favoriteId))
        assertEquals(listOf(entry), AccountManager.rematchFavorites(listOf(entry), setOf("z"), channels, finder) { true })
    }

    /** F1: on Main and under the favourites lock, so nothing is worked out while every account is still there. */
    @Test
    fun `matching again does nothing while every favourite's account is there`() {
        var finders = 0
        val entries = listOf("a:1\nh\nhash\n1\nOne", "c1", "old:0")
        val channels = listOf(channel("a:1", "One", "http://h/1", "a"), channel("a:2", "Two", "http://h/2", "a"))
        val result = AccountManager.rematchFavorites(entries, setOf("a"), channels, finderOf = { finders++; null })
        assertEquals(entries, result)
        assertEquals(0, finders)
    }

    /** B1: a deleted account's favourites never go to an account that was already there, only to one added later. */
    @Test
    fun `a deleted account's favourites go only to an account added after it`() = runTest {
        needsConversion = false
        accounts = listOf(xtream("d"), xtream("e"))
        val manager = manager()
        manager.awaitInitialLoad()
        manager.toggleFavorite(manager.channels.value.single { it.id == "d:1" })

        manager.deleteAccount("d")
        assertEquals(emptySet<String>(), manager.favoriteIds())
        assertEquals(listOf("d:1"), stored.map(::favoriteId))
        manager.loadAllChannels()
        assertEquals(emptySet<String>(), manager.favoriteIds())

        manager.addAccount(xtream("f"))
        assertEquals(setOf("f:1"), manager.favoriteIds())
        assertNoLogin(stored)
    }

    /** Two deleted accounts with one login, [first] deleted first, while [existing] was there all along. */
    private suspend fun deletedTwins(first: String, then: String): AccountManager {
        needsConversion = false
        accounts = listOf(xtream("d"), xtream("e"), xtream("x"))
        val manager = manager()
        manager.awaitInitialLoad()
        manager.toggleFavorite(manager.channels.value.single { it.id == "d:1" })
        manager.toggleFavorite(manager.channels.value.single { it.id == "e:1" })
        manager.toggleFavorite(manager.channels.value.single { it.id == "e:2" })
        manager.deleteAccount(first)
        manager.deleteAccount(then)
        assertEquals(emptySet<String>(), manager.favoriteIds())
        return manager
    }

    /** parity-z8d, as iOS: each re-added account takes back one deleted account's favourites, the earliest deleted. */
    @Test
    fun `re-added accounts with one login each take back one deleted account's favourites`() = runTest {
        val manager = deletedTwins("d", "e")
        manager.addAccount(xtream("f"))
        assertEquals(setOf("f:1"), manager.favoriteIds())
        assertEquals(3, stored.size) // e's stay, hidden
        manager.loadAllChannels()
        assertEquals(setOf("f:1"), manager.favoriteIds())

        manager.addAccount(xtream("g"))
        assertEquals(setOf("f:1", "g:1", "g:2"), manager.favoriteIds())
        assertEquals(listOf("f:1", "g:1", "g:2"), stored.map(::favoriteId))
        assertNoLogin(stored)
    }

    @Test
    fun `the account deleted first is taken back first, not the one favourited first`() = runTest {
        val manager = deletedTwins("e", "d")
        manager.addAccount(xtream("f"))
        assertEquals(setOf("f:1", "f:2"), manager.favoriteIds())
        manager.addAccount(xtream("g"))
        assertEquals(setOf("f:1", "f:2", "g:1"), manager.favoriteIds())
    }

    @Test
    fun `removing a taken-back favourite keeps the other deleted account's for a later re-add`() = runTest {
        val manager = deletedTwins("d", "e")
        manager.addAccount(xtream("f"))
        manager.toggleFavorite(manager.channels.value.single { it.id == "f:1" })
        assertEquals(emptySet<String>(), manager.favoriteIds())
        manager.loadAllChannels()
        assertEquals(emptySet<String>(), manager.favoriteIds())

        manager.addAccount(xtream("g"))
        assertEquals(setOf("g:1", "g:2"), manager.favoriteIds())
    }

    /** A shared stream saved under its login before tkxx, as `user:pass@host` (fake login). */
    private val sharedURL = "http://user:pass@example.com/live/1.ts"
    private val sharedOldKey = "user:pass@example.com|$sharedURL"
    private fun shared(id: String, name: String = "user:pass@example.com") =
        CustomPlaylistEntry(id = id, name = name, streamURL = sharedURL)

    /** The real CustomPlaylistManager, which renames on its read (t1vs), over [onDisk] in [persistence]. */
    private fun realPlaylists(onDisk: MutableList<List<CustomPlaylist>>): CustomPlaylistManager {
        coEvery { persistence.loadCustomPlaylistsResult() } answers { Result.success(onDisk.last()) }
        coEvery { persistence.saveCustomPlaylists(any()) } answers { onDisk += firstArg<List<CustomPlaylist>>() }
        return CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
    }

    private fun managerWith(playlists: CustomPlaylistManager) = AccountManager(
        persistenceService = persistence,
        client = OkHttpClient(),
        sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
        espnScoreService = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        customPlaylistManager = playlists,
        audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
        bookPlaces = { mockk(relaxed = true) },
    )

    private fun inPlaylist(vararg entries: CustomPlaylistEntry) =
        listOf(CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "G", entries = entries.toList()))))

    private fun AccountManager.starred(playlists: CustomPlaylistManager) =
        playlists.playlists.value.flatMap { p -> p.groups.flatMap { g -> g.entries.map { it.asChannel(g.name) } } }
            .filter { favoriteKey(it) in favoriteKeys.value }.map { it.id }.toSet()

    /**
     * ey3n: upgrading from before bxtw and t1vs at once. The playlist read renames the entry before the favourites
     * are matched by `name|stream address`; the favourite must still go to that entry, then the name is renamed.
     */
    @Test
    fun `an old favourite of an entry renamed for its login is kept, from the old file or the kept copy`() = runTest {
        for (converted in listOf(false, true)) {
            needsConversion = !converted
            stored = if (converted) listOf("old:0") else listOf(sharedOldKey)
            keptCopy = if (converted) listOf(sharedOldKey) else emptyList()
            accounts = listOf(xtream("a"))
            val onDisk = mutableListOf(inPlaylist(shared("s1")))
            val playlists = realPlaylists(onDisk)
            val manager = managerWith(playlists)
            manager.awaitInitialLoad()

            assertEquals("converted=$converted", listOf("s1"), stored.map(::favoriteId))
            assertEquals(setOf("s1"), manager.starred(playlists))

            // The next launch renames it, and the favourite stays with it.
            val next = realPlaylists(onDisk)
            val nextManager = managerWith(next)
            nextManager.awaitInitialLoad()
            assertEquals("example.com", onDisk.last().single().groups.single().entries.single().name)
            assertEquals(setOf("s1"), nextManager.starred(next))
            assertNoLogin(stored)
        }
    }

    /** ey3n, the other way: an entry that already had the name the rename gives never takes the old favourite. */
    @Test
    fun `an old favourite never goes to another entry with the renamed name`() = runTest {
        stored = listOf(sharedOldKey)
        accounts = listOf(xtream("a"))
        val onDisk = mutableListOf(inPlaylist(shared("s1"), shared("s2", name = "example.com")))
        val playlists = realPlaylists(onDisk)
        val manager = managerWith(playlists)
        manager.awaitInitialLoad()

        assertEquals(listOf("s1"), stored.map(::favoriteId))
        assertEquals(setOf("s1"), manager.starred(playlists))
    }

    /** c5nz: the launch that matches an old favourite also renames the entry it kept its login name for. */
    @Test
    fun `an entry kept for its old favourite is renamed in the launch that matches it`() = runTest {
        for (converted in listOf(false, true)) {
            needsConversion = !converted
            stored = if (converted) listOf("old:0") else listOf(sharedOldKey)
            keptCopy = if (converted) listOf(sharedOldKey) else emptyList()
            accounts = listOf(xtream("a"))
            val onDisk = mutableListOf(inPlaylist(shared("s1")))
            val playlists = realPlaylists(onDisk)
            val manager = managerWith(playlists)
            manager.awaitInitialLoad()

            assertEquals("converted=$converted", listOf("s1"), stored.map(::favoriteId))
            assertEquals("example.com", onDisk.last().single().groups.single().entries.single().name)
            assertEquals("example.com", playlists.playlists.value.single().groups.single().entries.single().name)
            assertEquals(setOf("s1"), manager.starred(playlists))
            assertNoLogin(stored)
        }
    }

    /**
     * 9f2j by design: an old favourite that matches no channel is never dropped, also when its account loaded and
     * when another account shares its server. (Stream 9: a renamed channel is found by its address, ubwe.)
     */
    @Test
    fun `an old favourite no channel has is kept, also with two accounts on one server`() = runTest {
        for (accountsHere in listOf(listOf(xtream("a")), listOf(xtream("a"), xtream("b", login = "u2")))) {
            needsConversion = true
            stored = listOf(oldKey("Old Name", 9))
            keptCopy = emptyList()
            accounts = accountsHere
            manager().awaitInitialLoad()

            assertEquals("accounts=${accountsHere.map { it.id }}", listOf("old:0"), stored)
        }
    }

    /** 9f2j by design: an account that loads no channels (an outage can read as none) keeps its old favourites. */
    @Test
    fun `an Xtream account loading no channels keeps its old favourite`() = runTest {
        accounts = listOf(Account("e", "E", AccountType.XtreamCodes("${host()}/empty", user, password)))
        stored = listOf("One|${host()}/empty/live/$user/$password/1.ts")
        manager().awaitInitialLoad()

        assertEquals(listOf("old:0"), stored)
    }

    /** 9f2j by design, with 1wr: a deleted account's old favourite stays for when it is added again, also on a shared server. */
    @Test
    fun `a deleted account's old favourite is kept`() = runTest {
        accounts = listOf(xtream("a"))
        stored = listOf("One|http://gone.example/live/$user/$password/1.ts", "One|${host()}/live/other/other-made-up-pw/1.ts")
        manager().awaitInitialLoad()

        assertEquals(listOf("old:0", "old:1"), stored)
    }

    /** c56r: channels the parser gives now, for account [account], as AccountManager keeps them. */
    private fun parsedNow(account: String): List<Channel> =
        com.adagiostream.android.service.parsing.M3UParser(OkHttpClient())
            .parseContent("#EXTINF:-1 tvg-name=\"BBC1.uk\",BBC One HD\nhttp://h/live/fan/pw/1.ts")
            .map { it.copy(id = "$account:${it.id}", accountId = account) }

    /** c56r: a favourite saved before the shown name became the comma text still comes back after a re-add. */
    @Test
    fun `a favourite with a finder made by the old parser still rematches (c56r)`() {
        val now = parsedNow("z").single()
        assertEquals("BBC One HD", now.name)
        // The old parser named it by tvg-name.
        val old = now.copy(id = "gone:" + now.id.removePrefix("z:"), accountId = "gone", name = "BBC1.uk", keyName = null)
        val entry = old.id + "\n" + AccountManager.channelFinder(old, "fan")
        assertEquals(
            listOf(now.id),
            AccountManager.rematchFavorites(listOf(entry), setOf("z"), listOf(now), { AccountManager.channelFinder(it, "fan") }).map(::favoriteId),
        )
    }

    /** c56r: an old `name|stream address` key, written with the tvg-name, still migrates. */
    @Test
    fun `an old-format key of a tvg-name channel still migrates (c56r)`() {
        val channels = parsedNow("z")
        assertEquals(
            listOf(channels.single().id),
            AccountManager.matchOldFavorites(listOf("old:0"), listOf("BBC1.uk|http://h/live/fan/pw/1.ts"), channels).map(::favoriteId),
        )
    }
}
