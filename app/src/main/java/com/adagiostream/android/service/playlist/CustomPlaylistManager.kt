package com.adagiostream.android.service.playlist

import android.content.Context
import com.adagiostream.android.defaultStreamName
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.oldFavoriteHash
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.unreadableMessage
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import com.adagiostream.android.widget.NowPlayingWidgetProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CustomPlaylistManager @Inject constructor(
    private val persistenceService: PersistenceService,
    /** For the widget's copy of an entry name (uhoy). */
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _playlists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    val playlists: StateFlow<List<CustomPlaylist>> = _playlists.asStateFlow()
    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val _saveError = MutableStateFlow<String?>(null)
    /** The last change that could not be stored, and so was undone. */
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    /** Held for each read, change and reset, so they run one at a time, in call order. */
    private val mutex = Mutex()
    /** The stored playlists were not read, so the list in memory must not be saved over them. */
    private var unread = true

    init {
        loadPlaylists()
    }

    private fun loadPlaylists() {
        _isLoaded.value = false
        _loadError.value = null
        scope.launch {
            try {
                mutex.withLock { read() }
            } finally {
                _isLoaded.value = true
            }
        }
    }

    /** Call with [mutex] held. */
    private suspend fun read() {
        persistenceService.loadCustomPlaylistsResult()
            .onSuccess { stored ->
                // ey3n: not an entry an old favourite still names, which would no longer match it (and when they
                // can't be read, none): renamed at a read after the favourites are matched by channel.
                val pending = try {
                    persistenceService.pendingOldFavorites()
                } catch (_: IOException) {
                    // Only a file that can't be read for the moment; a broken one reads as empty (readList).
                    null
                }
                val renamed = if (pending == null) stored else withoutLoginNames(stored, pending)
                _playlists.value = renamed
                unread = false
                _loadError.value = null
                if (renamed == stored) return@onSuccess
                // Before the store forgets the old names: a failed save renames again at the next read (uhoy). So
                // does a widget that could not store its new name, as the file then keeps the old names (zxbu).
                if (!NowPlayingWidgetProvider.renameChannel(context, renamedNames(stored, renamed))) return@onSuccess
                // Stored in one step or not at all: on a failure the file stays as it was, and the next read renames again.
                try {
                    persistenceService.saveCustomPlaylists(renamed)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    DebugLogger.log("Could not save renamed playlists", DebugLogger.Category.GENERAL)
                    _saveError.value = SAVE_ERROR
                }
            }
            .onFailure {
                // Broken for good: go on without them. The next save keeps a copy of the file.
                unread = it !is IllegalArgumentException
                _loadError.value = "Custom channel groups could not be loaded."
            }
    }

    /** Renames what the last read kept for an old favourite, once the favourites are matched (c5nz). */
    suspend fun renameLoginNames() = mutex.withLock { if (!unread) read() }

    /**
     * beads_adagio-fgnl: entries' [CustomPlaylistEntry.sourceChannelID] by their channel's new ID in [ids]. Only once
     * read; answers how many changed. Throws when they can't be stored, with nothing changed.
     */
    suspend fun renameSourceChannelIds(ids: Map<String, String>): Int = mutex.withLock {
        if (unread) return@withLock 0
        var count = 0
        val updated = _playlists.value.map { playlist ->
            playlist.copy(groups = playlist.groups.map { group ->
                group.copy(entries = group.entries.map { entry ->
                    ids[entry.sourceChannelID]?.let { count++; entry.copy(sourceChannelID = it) } ?: entry
                })
            })
        }
        if (count == 0) return@withLock 0
        persistenceService.saveCustomPlaylists(updated)
        _playlists.value = updated
        count
    }

    fun retryLoad() {
        if (!_isLoaded.value) return
        loadPlaylists()
    }

    /**
     * The only way to change the playlists: one change at a time, after the read at launch, on the list as it is
     * by then, and in memory only once stored. A failure changes nothing; see [saveError]. Answers null once stored,
     * else why not: this change's reason, which [saveError] may no longer hold by then (b9s8, deuc.2, z1na).
     */
    private fun mutate(block: MutableList<CustomPlaylist>.() -> Unit): Deferred<String?> = scope.async {
        mutex.withLock {
            try {
                if (unread) read()
                check(!unread)
                val current = _playlists.value
                val updated = current.toMutableList().apply(block)
                // Nothing changed (a stale screen's change): nothing to store, and an earlier error stays.
                if (updated.size == current.size && updated.indices.all { updated[it] === current[it] }) {
                    return@withLock null
                }
                persistenceService.saveCustomPlaylists(updated)
                _playlists.value = updated
                _saveError.value = null
                null
            } catch (e: Exception) {
                // Without the cause, which can quote an address.
                DebugLogger.log("Could not save playlists", DebugLogger.Category.GENERAL)
                when {
                    e is Gone -> GONE_ERROR
                    // Still unread: say why, and the way out (iOS: refusedMessage).
                    unread -> unreadableMessage("playlists", forGood = false)
                    else -> SAVE_ERROR
                }.also { _saveError.value = it }
            }
        }
    }

    // Playlist operations

    fun addPlaylist(playlist: CustomPlaylist): Deferred<String?> = mutate { add(playlist) }

    fun renamePlaylist(playlistId: String, name: String): Deferred<String?> = mutate {
        val i = indexOfFirst { it.id == playlistId }
        if (i >= 0) this[i] = this[i].copy(name = name, updatedAt = System.currentTimeMillis())
    }

    fun deletePlaylist(playlistId: String) {
        mutate { removeAll { it.id == playlistId } }
    }

    fun movePlaylists(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        mutate {
            val item = removeAt(fromIndex)
            add(toIndex, item)
        }
    }

    /** Waits for the changes made before it, so that they don't store the old playlists again. */
    suspend fun resetAll() = mutex.withLock {
        _playlists.value = emptyList()
        unread = false
        _saveError.value = null
        _loadError.value = null
    }

    // Group operations

    fun addGroup(group: CustomPlaylistGroup, playlistId: String): Deferred<String?> =
        mutatePlaylist(playlistId, adds = true) { it.copy(groups = it.groups + group) }

    fun renameGroup(groupId: String, name: String, playlistId: String): Deferred<String?> =
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map {
                if (it.id == groupId) it.copy(name = name) else it
            })
        }

    fun deleteGroup(groupId: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.filter { it.id != groupId })
        }
    }

    /** As iOS moveGroups. A move out of range (a stale screen) changes and stores nothing. */
    fun moveGroups(fromIndex: Int, toIndex: Int, playlistId: String): Deferred<String?> =
        mutatePlaylist(playlistId) { playlist ->
            playlist.groups.moved(fromIndex, toIndex)?.let { playlist.copy(groups = it) } ?: playlist
        }

    // Entry operations

    fun addEntry(entry: CustomPlaylistEntry, groupId: String, playlistId: String): Deferred<String?> =
        mutatePlaylist(playlistId, adds = true) { playlist ->
            if (playlist.groups.none { it.id == groupId }) throw Gone() // not added, so not saved either: see [mutatePlaylist]
            playlist.copy(groups = playlist.groups.map { group ->
                if (group.id == groupId) group.copy(entries = group.entries + entry) else group
            })
        }

    fun removeEntry(entryId: String, groupId: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map { group ->
                if (group.id == groupId) group.copy(entries = group.entries.filter { it.id != entryId }) else group
            })
        }
    }

    /**
     * Puts the group's entries in the order of [ids], as iOS moveEntries does in one step (aeie). By ID, so a change
     * stored meanwhile is kept: an entry not in [ids] (added since) goes last, an ID no longer there is ignored, and
     * nothing is dropped. Each entry stays as it is. Same order, or no such group: nothing is stored.
     */
    fun orderEntries(ids: List<String>, groupId: String, playlistId: String): Deferred<String?> =
        mutatePlaylist(playlistId) { playlist ->
            val gi = playlist.groups.indexOfFirst { it.id == groupId }
            val group = playlist.groups.getOrNull(gi) ?: return@mutatePlaylist playlist
            val rank = ids.withIndex().associate { (i, id) -> id to i }
            // Stable, so entries not in [ids] keep their order among themselves.
            val entries = group.entries.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
            if (entries == group.entries) return@mutatePlaylist playlist
            playlist.copy(groups = playlist.groups.toMutableList().apply { this[gi] = group.copy(entries = entries) })
        }

    /** This list with [from] moved to [to]; null when they're the same or either is out of range. */
    private fun <T> List<T>.moved(from: Int, to: Int): List<T>? =
        if (from == to || from !in indices || to !in indices) null else toMutableList().apply { add(to, removeAt(from)) }

    // Convenience

    fun addChannel(channel: Channel, groupId: String, playlistId: String): Deferred<String?> =
        addEntry(CustomPlaylistEntry(channel), groupId, playlistId)

    // M3U Export

    fun exportAsM3U(playlistId: String): String {
        val playlist = _playlists.value.find { it.id == playlistId } ?: return ""
        val sb = StringBuilder("#EXTM3U\n")
        for (group in playlist.groups) {
            for (entry in group.entries) {
                val logo = entry.logoURL?.let { " tvg-logo=\"${sanitizeM3UAttribute(it)}\"" } ?: ""
                sb.append("#EXTINF:-1$logo group-title=\"${sanitizeM3UAttribute(group.name)}\",${sanitizeM3UValue(entry.name)}\n")
                sb.append("${sanitizeM3UValue(entry.streamURL)}\n")
            }
        }
        return sb.toString()
    }

    private fun sanitizeM3UAttribute(value: String): String =
        value.replace("\"", "").replace("\n", " ").replace("\r", " ")

    private fun sanitizeM3UValue(value: String): String =
        value.replace("\n", " ").replace("\r", " ")

    // Internal helper

    /**
     * When the playlist is not there, a change that [adds] fails with [GONE_ERROR] (as after the playlist's creation
     * could not be saved, or its delete): saving nothing would clear [saveError], and what was to be added would be gone without a
     * word. Any other change has nothing left to change, as on a screen left open after a delete (deuc.3), and so
     * stores nothing.
     */
    private fun mutatePlaylist(
        playlistId: String,
        adds: Boolean = false,
        transform: (CustomPlaylist) -> CustomPlaylist,
    ): Deferred<String?> = mutate {
        val i = indexOfFirst { it.id == playlistId }
        if (i < 0) {
            if (adds) throw Gone()
            return@mutate
        }
        // The same playlist back: nothing changed, so nothing is stored (see [mutate]).
        val changed = transform(this[i])
        if (changed !== this[i]) this[i] = changed.copy(updatedAt = System.currentTimeMillis())
    }

    /** What a change adds to is not there: [GONE_ERROR] (70sd). */
    private class Gone : Exception()

    companion object {
        const val SAVE_ERROR = "Could not save your playlists."
        /** An add to a playlist or group that is not there (deleted, or never stored): 70sd. */
        const val GONE_ERROR = "That playlist or group no longer exists."

        /**
         * Whether any line of [m3u], a file from [exportAsM3U], holds a login (user info, an Xtream
         * `/live/<user>/<pass>` path, a login query): whatever [UrlSanitizer.redact] would hide. `#EXTINF` lines too,
         * as a logo address or a name can hold one (parity-ycn).
         */
        fun m3uHoldsLogin(m3u: String): Boolean =
            m3u.lineSequence().filter { it.isNotBlank() }.any { UrlSanitizer.redact(it) != it }

        /**
         * Builds before tkxx could name a shared stream `user:pass@host` (beads_adagio-t1vs, iOS j43s). Such a name
         * gets the one a share gets now; only the name changes, and a second run changes nothing. For every reader of
         * the stored playlists: the manager's read, and Export My Data's. Not an entry that is one of the old
         * favourites [keep] (`name|stream address`), which match by that name (ey3n).
         */
        fun withoutLoginNames(playlists: List<CustomPlaylist>, keep: List<String> = emptyList()): List<CustomPlaylist> {
            // By hash, as the kept copy holds them (cahj).
            val kept = keep.mapTo(HashSet(), ::oldFavoriteHash)
            return playlists.map { p ->
                p.copy(groups = p.groups.map { g ->
                    g.copy(entries = g.entries.map { e ->
                        val name = defaultStreamName(e.streamURL)
                        // As AccountManager.oldKeys: the address as it is, or decoded.
                        val named = kept.isNotEmpty() && listOf(e.streamURL, decoded(e.streamURL))
                            .any { oldFavoriteHash("${e.name}|$it") in kept }
                        if (e.name != name && !named && holdsLogin(e.name, e.streamURL)) e.copy(name = name) else e
                    })
                })
            }
        }

        /** Old name to new name of each entry [withoutLoginNames] renamed, from [before] and its result [after]. */
        private fun renamedNames(before: List<CustomPlaylist>, after: List<CustomPlaylist>): Map<String, String> {
            fun names(p: List<CustomPlaylist>) = p.flatMap { it.groups }.flatMap { it.entries }.map { it.name }
            return names(before).zip(names(after)).filter { (old, new) -> old != new }.toMap()
        }

        /**
         * Whether [name] holds, ignoring case, [url] whole, or, raw or percent-decoded, a `user:password` of it (both
         * non-empty), its `user@host`, or its password of at least [MIN_PASSWORD] characters. A user name alone, `@`,
         * path or query don't count. As iOS ShareURLValidation.nameHoldsLogin.
         */
        internal fun holdsLogin(name: String, url: String): Boolean =
            loginPieces(url, withPassword = true).any { name.contains(it, ignoreCase = true) }

        /**
         * What of [url] counts as its login in a name, for [holdsLogin]: [url] whole, and for each of [logins]
         * `user:password`, `user@host`, and only [withPassword], the password alone. Without it for names of other
         * things (saved songs, uhoy), which a short word as a password ("radio") would rename.
         */
        internal fun loginPieces(url: String, withPassword: Boolean): List<String> {
            val rest = url.substringAfter("://", "")
            // At most MAX_LOOSE characters (a host name is at most 253), so no address makes this one copy, or one
            // scan of the address, per `@`. A cut host matches more names: the safe side.
            val parsedHost = UrlSanitizer.host(url)?.take(MAX_LOOSE)
            val pieces = mutableListOf(url)
            for (login in logins(url)) {
                val user = login.substringBefore(':')
                val password = login.substringAfter(':', "")
                val start = minOf(login.length + 1, rest.length)
                val host = parsedHost ?: rest.substring(start, minOf(start + MAX_LOOSE, rest.length)).takeWhile { it !in "/?#" }
                for ((u, p) in listOf(user to password, decoded(user) to decoded(password))) {
                    if (withPassword && p.length >= MIN_PASSWORD) pieces += p
                    if (u.isNotEmpty() && p.isNotEmpty()) pieces += "$u:$p"
                    if (u.isNotEmpty()) pieces += "$u@$host"
                }
            }
            return pieces.filter { it.isNotEmpty() }
        }

        /**
         * Each `user:password` (or `user`) [url] may start with, "" for none. As a URL parser reads it: up to the last
         * `@` before the first `/ ? #`. And, for a raw `/ ? # @` in the password (4ug1): a user name without
         * `/ ? # @ [`, then up to each later `@`. Not where the password is a port and path (`h:8080/x?m=a@b.c`),
         * unless a host (`%` too: an encoded non-ASCII name) and `/ ? # :` follow the `@`, or, with no `?` in the
         * password, the host ends the address (`bob:12/ss@h.example`), as iOS x1mr. A loose user name and
         * password are at most [MAX_LOOSE] characters each, as in its `\S{0,256}@`: so any address, of any length or
         * number of `@`, gives at most that many short candidates (PR #136).
         * ponytail: `bob:12?ss@h.example` with nothing after the host reads as a port, so its login is missed; as in logs.
         */
        internal fun logins(url: String): List<String> {
            val rest = url.substringAfter("://", "")
            val strict = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringBeforeLast('@', "")
            val colon = rest.indexOf(':')
            if (colon !in 1..MAX_LOOSE || rest.substring(0, colon).any { it in "/?#@[" }) return listOf(strict)
            val loose = (colon + 1..minOf(colon + 1 + MAX_LOOSE, rest.length - 1)).filter { rest[it] == '@' }.map { rest.substring(0, it) }.filter { login ->
                val password = login.substring(colon + 1)
                !portAndPath.matches(password) || hostAndDelimiter.matchesAt(rest, login.length + 1) ||
                    ('?' !in password && hostAtEnd.matchesAt(rest, login.length + 1))
            }
            return (listOf(strict) + loose).distinct()
        }

        private const val MAX_LOOSE = 256
        private val portAndPath = Regex("""\d{1,5}[/?].*""", RegexOption.DOT_MATCHES_ALL)
        // ponytail: an IPv6 `[...]` or raw non-ASCII host after a raw `/` in the password is missed; no provider has one.
        private val hostAndDelimiter = Regex("""[\w.%-]{1,256}[/?#:]""")
        private val hostAtEnd = Regex("""[\w.%-]{1,256}\z""")

        /**
         * `+` stays a `+`: these are addresses, not form bodies. Each run of `%XX` escapes is decoded on its own, so a
         * bad escape (`%zz`, a stray `%`) stays as it is and leaves the rest decoded (4ug1).
         */
        internal fun decoded(text: String): String = escapeRun.replace(text) { m ->
            runCatching { URLDecoder.decode(m.value, "UTF-8") }.getOrDefault(m.value)
        }

        private val escapeRun = Regex("""(?:%[0-9A-Fa-f]{2})+""")

        /** Shorter passwords (`1`) are too likely in a name the user chose (`BBC 1`). */
        private const val MIN_PASSWORD = 4
    }
}
