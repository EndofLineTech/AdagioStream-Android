package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/**
 * Builds before tkxx could save a shared stream as `user:pass@host` (beads_adagio-t1vs, iOS j43s). Loading renames
 * entries whose name holds their own login, and only their name.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CustomPlaylistLoginNameTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun entry(name: String, url: String, channel: String? = null) =
        CustomPlaylistEntry(name = name, streamURL = url, logoURL = "https://example.com/logo.png", sourceChannelID = channel)

    /** Leaked names (index → new name) among names the user chose. */
    private val renames = listOf(
        entry("user:pass@example.com", "http://user:pass@example.com") to "example.com",
        entry("http://user:pass@example.com/live/1.ts", "http://user:pass@example.com/live/1.ts") to "example.com",
        entry("USER:PASS@EXAMPLE.COM:8080", "http://user:pass@example.com:8080") to "example.com",
        entry("Radio pass", "http://user:pass@example.com/3.ts") to "example.com",
        entry("p@ss radio", "http://user:p%40ss@example.com/4.ts") to "example.com",
        entry("user@example.com", "http://user:pass@example.com/5.ts") to "example.com",
        // user:password and user@host count decoded too.
        entry("me@x.com:abc@h", "http://me%40x.com:abc@h") to "h",
        entry("me@x.com@h", "http://me%40x.com:abc@h/1.ts") to "h",
        entry("user:pass@example.com", "http://user:pass@example.com/a@b") to "Shared Stream",
        // The password is in the host: renamed to the host once, and the host is then kept (see the second run).
        entry("admin:example@example.com", "http://admin:example@example.com") to "example.com",
        // A password under 4 characters still counts in the full address, user:password and user@host.
        entry("u:1@example.com", "http://u:1@example.com/1.ts") to "example.com",
        entry("u@example.com", "http://u:1@example.com/1.ts") to "example.com",
        // A raw / ? # in the password (4ug1): the login runs to a later @. No clear host, so the plain name.
        entry("pa/ss radio", "http://bob:pa/ss@h.example/x") to "Shared Stream",
        entry("bob:pa?ss", "http://bob:pa?ss@h.example/x") to "Shared Stream",
        entry("bob@h.example", "http://bob:pa#ss@h.example/x") to "Shared Stream",
        entry("12/ss FM", "http://bob:12/ss@h.example/x") to "Shared Stream",
        // Nothing after the host (iOS x1mr), and a percent-encoded host (an encoded non-ASCII name).
        entry("Radio bob:12/ss", "http://bob:12/ss@h.example") to "Shared Stream",
        entry("Radio 12/ss", "http://bob:12/ss@h.example") to "Shared Stream",
        entry("bob@h.example", "http://bob:12/ss@h.example") to "Shared Stream",
        entry("Radio 12/ss", "http://bob:12/ss@m%C3%BCnchen.de/x") to "Shared Stream",
        entry("bob@h%2Dx.example", "http://bob:12/ss@h%2Dx.example") to "Shared Stream",
        // A bad escape elsewhere still lets the rest decode (4ug1).
        entry("s3cret%zz/x", "http://alice:s3cret%zz%2Fx@h.example/1.ts") to "h.example",
    )

    /** Names the user chose, or that hold no more than a user name, `@`, path or query: never touched. */
    private val keeps = listOf(
        entry("ESPN @ Night", "http://e:secret@example.com/live/1.ts"),
        entry("Kitchen Radio", "http://k:secret@example.com/2.ts"),
        // user:password counts only when both are there: an empty password leaves "BBC: News" alone.
        entry("BBC: News", "http://bbc:@example.com/1.ts"),
        entry("user:@example.com", "http://user:@example.com/6.ts"),
        // A password alone counts only from 4 characters.
        entry("BBC 1", "http://u:1@example.com/1.ts"),
        entry("Radio abc", "http://user:abc@example.com/1.ts"),
        entry("user", "http://user:pass@example.com/3.ts"),
        entry("@", "http://user:pass@example.com/4.ts"),
        entry("live 1.ts", "http://example.com/live/1.ts?token=abc"),
        entry("token=abc", "http://example.com/live/1.ts?token=abc"),
        entry("BBC One", "http://example.com/live/user/pass/4.ts", channel = "c4"),
        entry("", "http://user:pass@example.com/6.ts"),
        entry("Some Radio", ""),
        // An @ in the query, a port, IPv6: as before (4ug1).
        entry("Mail a@b.c", "http://h.example/x?mail=a@b.c"),
        entry("h.example:8080", "http://h.example:8080/p?mail=a@b.c"),
        entry("Jazz [2001:db8::1]", "http://[2001:db8::1]:8000/x?m=a@b.c"),
        entry("Kitchen Radio", "http://bob:12/ss@h.example"),
        // An @ in the query at the very end: a port and path, not a login.
        entry("Jazz h.example@b.c", "http://h.example:8080/p?mail=a@b.c"),
    )

    private fun stored() = listOf(
        CustomPlaylist(
            name = "Mine",
            groups = listOf(
                CustomPlaylistGroup(name = "Shared", entries = renames.map { it.first }),
                CustomPlaylistGroup(name = "Kept", entries = keeps),
            ),
            createdAt = 1,
            updatedAt = 2,
        ),
        CustomPlaylist(name = "Empty", createdAt = 3, updatedAt = 4),
    )

    private fun expected(input: List<CustomPlaylist>) = input.map { p ->
        p.copy(groups = p.groups.map { g ->
            g.copy(entries = g.entries.map { e -> renames.firstOrNull { it.first === e }?.let { e.copy(name = it.second) } ?: e })
        })
    }

    @Test
    fun `renames only names holding their login and keeps everything else`() {
        val input = stored()
        val output = CustomPlaylistManager.withoutLoginNames(input)
        // Data classes: ids, addresses, logos, source channels, order, groups and timestamps all compared.
        assertEquals(expected(input), output)
        assertEquals(keeps, output[0].groups[1].entries)
        assertEquals(output, CustomPlaylistManager.withoutLoginNames(output))
    }

    @Test
    fun `no renamed name holds its login`() {
        for (e in CustomPlaylistManager.withoutLoginNames(stored())[0].groups[0].entries) {
            for (piece in listOf("user:", "pass", "p@ss", "user@", "admin", "u:1", "u@", "me@x", "me%40x", "pa/ss", "pa?ss", "bob", "12/ss", "s3cret")) {
                assertFalse(e.name.contains(piece, ignoreCase = true))
            }
        }
    }

    @Test
    fun `a long stored address with many at signs is checked quickly, and a password with an at under the cap is still found (PR 136)`() {
        val long = "http://a:" + "@".repeat(65_536) + "/x"
        val input = listOf(CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(
            entry("Jazz", long), entry("Jazz", "http://" + "b".repeat(65_536) + ":" + "@".repeat(65_536)),
        )))))
        val started = System.nanoTime()
        assertEquals(input, CustomPlaylistManager.withoutLoginNames(input))
        // What is held: a few copies of the address, never one per at sign.
        for (url in input[0].groups[0].entries.map { it.streamURL }) {
            assertTrue("too much memory", CustomPlaylistManager.loginPieces(url, withPassword = true).sumOf { it.length } < 16 * url.length)
        }
        assertTrue("too slow", System.nanoTime() - started < 5_000_000_000L)

        val password = "p@" + "s".repeat(200) + "/x"
        val url = "http://bob:$password@h.example/1.ts"
        assertTrue(CustomPlaylistManager.holdsLogin("Radio $password", url))
        assertTrue(CustomPlaylistManager.holdsLogin("bob@h.example", url))
    }

    @Test
    fun `a long host after many at signs is never copied once per at sign (PR 136 round 3)`() {
        val url = "http://a:" + "@".repeat(257) + "h".repeat(65_536)
        val input = listOf(CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(entry("Jazz", url))))))
        val started = System.nanoTime()
        assertEquals(input, CustomPlaylistManager.withoutLoginNames(input))
        assertTrue("too much memory", CustomPlaylistManager.loginPieces(url, withPassword = true).sumOf { it.length } < 16 * url.length)
        assertTrue("too slow", System.nanoTime() - started < 5_000_000_000L)
    }

    private fun persistence(
        stored: List<CustomPlaylist>,
        pending: () -> List<String> = { emptyList() },
        save: (List<CustomPlaylist>) -> Unit = {},
    ) =
        mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(stored) }
            coEvery { pendingOldFavorites() } answers { pending() }
            coEvery { saveCustomPlaylists(any()) } answers { save(firstArg()) }
        }

    @Test
    fun `load shows and saves the renamed playlists once`() = runTest {
        val input = stored()
        val saved = mutableListOf<List<CustomPlaylist>>()
        val manager = CustomPlaylistManager(persistence(input, save = { saved += it }), RuntimeEnvironment.getApplication())

        assertNotEquals(input, expected(input))
        assertEquals(expected(input), manager.playlists.value)
        assertEquals(listOf(expected(input)), saved)
    }

    @Test
    fun `load saves nothing when no name holds a login`() = runTest {
        val clean = expected(stored())
        val persistence = persistence(clean)
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        assertEquals(clean, manager.playlists.value)
        coVerify(exactly = 0) { persistence.saveCustomPlaylists(any()) }
    }

    @Test
    fun `a failed save keeps the stored data, shows no login, and the next change or load renames again`() = runTest {
        val input = stored()
        var onDisk = input
        var full = true
        val persistence = persistence(input, save = {
            if (full) throw IOException("https://user:pass@example.com")
            onDisk = it
        })
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        assertEquals(input, onDisk)
        assertEquals(expected(input), manager.playlists.value)
        assertNotNull(manager.saveError.value)

        full = false
        manager.addPlaylist(CustomPlaylist(name = "New"))
        assertEquals(expected(input), onDisk.dropLast(1))

        onDisk = input
        val next = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
        assertEquals(expected(input), next.playlists.value)
        assertEquals(expected(input), onDisk)
    }

    /** ey3n: an entry an old favourite names by `name|stream address` keeps its name until that is matched. */
    @Test
    fun `an entry an old favourite names, or any while they can't be read, keeps its name for now`() = runTest {
        val input = stored()
        val favourite = renames[0].first
        val kept = CustomPlaylistManager(persistence(input, pending = { listOf("${favourite.name}|${favourite.streamURL}") }), RuntimeEnvironment.getApplication())
        val keptName = kept.playlists.value[0].groups[0].entries
        assertEquals(favourite.name, keptName[0].name)
        assertEquals(expected(input)[0].groups[0].entries.drop(1), keptName.drop(1))

        // cahj: the kept copy holds a hash of it, not the login.
        val hashed = com.adagiostream.android.service.persistence.keptOldFavorite("${favourite.name}|${favourite.streamURL}")
        assertFalse(hashed.contains(favourite.streamURL))
        val keptByHash = CustomPlaylistManager(persistence(input, pending = { listOf(hashed) }), RuntimeEnvironment.getApplication())
        assertEquals(kept.playlists.value, keptByHash.playlists.value)

        val unreadable = CustomPlaylistManager(persistence(input, pending = { throw IOException("unreadable") }), RuntimeEnvironment.getApplication())
        assertEquals(input, unreadable.playlists.value)
    }
}
