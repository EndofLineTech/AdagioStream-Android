package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.persistence.SafeFiles
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Disk-persisted offline progress queue for Audiobookshelf — port of iOS
 * `ABSProgressSyncQueue` (beads_adagio-59p.1.5).
 *
 * When the server is unreachable (or a session sync fails), progress updates
 * are queued here instead of dropped, then flushed in one
 * `PATCH /api/me/progress/batch/update` when connectivity returns (app
 * background, or before opening a new playback session).
 *
 * Semantics:
 *  - ONE entry per account and `(libraryItemId, episodeId)` pair — the place read last wins,
 *    by [AbsProgressUpdate.readOrder] and only then by `lastUpdate`, so neither a
 *    late stale update nor a clock set back can rewind a newer position, queued
 *    or already on the server ([synced]).
 *  - [flush] sends an account's own entries only ([isFor]), and of those only the ones for items its
 *    server has. The rest wait: an account that is off, signed out or deleted loses nothing.
 *  - [flush] clears ONLY the exact snapshot it sent: entries enqueued while
 *    the batch request is in flight survive for the next flush.
 *  - [flush] first reads the server's progress for each place and drops it when the server's is newer and not one this
 *    app sent this run: that is later progress from another device (beads_adagio-u5bp, parity-d0a, beads_adagio-buy2).
 *    A failed read keeps it.
 *  - [pendingPosition] seeds resume so reconnecting never rewinds behind a
 *    position reached offline.
 *
 * Persistence is a plain JSON array in [file] (app files dir), read at the first use and
 * deleted when the queue drains; see [read] and [persist] for a file that can't be read.
 *
 * A place goes when its server takes it, or when it is older than [EXPIRES_AFTER] and can't be sent: no account here
 * may take it, or its server no longer has the item ([send]). A deleted account's places stay, as on iOS: the same
 * user's account added again takes them (beads_adagio-e9h7).
 */
class ABSProgressSyncQueue(
    private val file: File,
    /** For temporary files and copies of damaged ones; see [SafeFiles]. */
    private val asideDir: File = file.parentFile!!,
    /** Wall clock, for [EXPIRES_AFTER], [ASK_AGAIN_AFTER] and [SET_ASIDE_AFTER]. */
    private val now: () -> Long = System::currentTimeMillis,
    /** All stored accounts; empty while they are not read. */
    private val accounts: () -> List<Account> = { emptyList() },
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val files = SafeFiles { asideDir }

    /** Takes the places while [file] can't be read, until [file] takes them all ([persist]). */
    private val meanwhile = File(file.parentFile, "${file.name}.meanwhile")

    /** Those of the two that were not read yet. They are not written. */
    private val unread = mutableSetOf(file, meanwhile)

    /** Both are read and [file] holds all: only then are places sent, or dropped because the server has newer ones. */
    private val settled get() = unread.isEmpty() && !meanwhile.exists()
    private var pending = emptyList<AbsProgressUpdate>()

    /** What was last written to [meanwhile], so that a move that keeps failing doesn't write it again each time. */
    private var inMeanwhile: List<AbsProgressUpdate>? = null

    /**
     * The newest place each server has, by its user (else the account), item and episode: the same user's two
     * accounts on one server share it (beads_adagio-e9h7).
     */
    private val sent = mutableMapOf<Triple<String?, String, String?>, AbsProgressUpdate>()

    /**
     * Every place, by the key of [sent], that a server took from this app this run: when the server's progress is one
     * of them, it is not another device's, however late it landed (beads_adagio-kpl5, beads_adagio-buy2). Each with
     * whether it was finished: a finished server place at one of them that this app sent unfinished was marked
     * finished elsewhere (beads_adagio-4jo7).
     * ponytail: one entry per sync of an item, held for the run; cap it if runs ever last weeks of syncing.
     */
    private val ownPlaces = mutableMapOf<Triple<String?, String, String?>, MutableSet<Pair<Double, Boolean>>>()

    /**
     * One flush at a time per user, see [flushKey]: two would send the same places, or an older one last
     * (beads_adagio-e9h7), also one to an account's old address and one to its new one (beads_adagio-h0fp).
     */
    private val flushes = ConcurrentHashMap<String, Mutex>()

    private val reads = AtomicLong()

    /**
     * The salt of the user hash in [PlaceOwner.user] (beads_adagio-nvm4): random, one for the app, and in [asideDir],
     * which is not backed up, so a hash in a backed-up [file] can't be tested against common names. Null until read.
     */
    private var key: ByteArray? = null
    private val keyFile = File(asideDir, "${file.name}.key")

    /** Items each server, by account, is known to have this session ([send]), and when one was last found missing. */
    private val itemsThere = ConcurrentHashMap.newKeySet<String>()
    private val itemsMissing = ConcurrentHashMap<String, Long>()

    /** Since when [file] can't be read, see [setAside]. */
    private var unreadableSince: Long? = null
    private var setAsideFailed = false

    /** The last [nextReadOrder] handed out before [deleteAll]: a place read by then is never taken again. */
    private var deletedUpTo = Long.MIN_VALUE

    /** For [AbsProgressUpdate.readOrder]: which place was read first since the app started, whatever the clock does. */
    fun nextReadOrder(): Long = reads.incrementAndGet()

    private val AbsProgressUpdate.fromBeforeDeletion get() = readOrder <= deletedUpTo

    /**
     * "Delete All My Data" (beads_adagio-4ifr): the files, their temporary files and copies, and all in memory. A
     * place read before, by a sync still running or the last one when playback stopped, is not taken afterwards
     * (beads_adagio-wewf). Throws when a file is still there.
     */
    fun deleteAll() = synchronized(lock) {
        deletedUpTo = reads.get()
        pending = emptyList()
        sent.clear()
        ownPlaces.clear()
        inMeanwhile = null
        key = null
        itemsThere.clear()
        itemsMissing.clear()
        unread.clear() // nothing left to read
        // Not through [files]: that keeps a copy of a file it could not read.
        // The temporary file beside it is from v1.0.127-157, which wrote it there.
        val ours = listOf(file, meanwhile, File(file.parentFile, file.name + SafeFiles.TEMPORARY)) +
            asideDir.listFiles().orEmpty().filter { it.name.startsWith(file.name) }
        ours.forEach { it.delete() }
        if (ours.any { it.exists() }) throw IOException("The audiobook places could not be deleted")
    }

    /** What the servers are known to have, for tests: none of it from before [deleteAll]. */
    internal fun sentPlaces(): List<AbsProgressUpdate> = synchronized(lock) { sent.values.toList() }

    private fun sentKey(update: AbsProgressUpdate) =
        Triple(update.owner?.user ?: update.owner?.accountId, update.libraryItemId, update.episodeId)

    private fun noteSent(update: AbsProgressUpdate) {
        sent.merge(sentKey(update), update, ::maxOf)
        ownPlaces.getOrPut(sentKey(update)) { mutableSetOf() } += update.currentTime to update.isFinished
    }

    /**
     * Whether [account]'s server has progress for [place] newer than it from another device, see [ownPlaces]. A finish
     * this app didn't send is another device's, also at this app's own place: marking a book finished in the web app
     * leaves its place as it was (beads_adagio-4jo7).
     */
    private fun AbsMediaProgress.newerThan(place: AbsProgressUpdate, account: Account): Boolean {
        if ((lastUpdate ?: 0) <= place.lastUpdate) return false
        val finished = isFinished == true
        return synchronized(lock) {
            ownPlaces[sentKey(place.copy(owner = owner(account, place.libraryItemId)))]
                ?.any { (time, sentFinished) -> time == currentTime && (sentFinished || !finished) } != true
        }
    }

    /**
     * [update] is about to go to [account]'s server: from now on, the server's progress at it is this app's, also when
     * the answer is lost or still on its way. One the server never gets is harmless here (beads_adagio-buy2).
     */
    fun sending(update: AbsProgressUpdate, account: Account) = synchronized(lock) {
        val own = update.copy(owner = owner(current(account), update.libraryItemId))
        ownPlaces.getOrPut(sentKey(own)) { mutableSetOf() } += own.currentTime to own.isFinished
    }

    /**
     * Reads what was not read yet (beads_adagio-2y9). Call before every use of [pending], with [lock] held. A file
     * that can't be read for the moment is tried again at the next use, and until then not written: places go to
     * [meanwhile], or stay in memory if that one can't be read either. A damaged one counts as empty, and a copy
     * of it is kept when it is replaced.
     */
    private fun read() {
        readFiles()
        rekey()
    }

    private fun readFiles() {
        if (settled) return // else also a failed move from [meanwhile] is tried again
        var merged = false
        for (source in unread.toList()) {
            val stored = load(source) ?: if (source == file && setAside()) emptyList() else continue
            unread -= source
            if (stored.isEmpty() && (pending.isEmpty() || source == meanwhile)) continue
            val before = pending
            if (before.isEmpty()) {
                pending = stored // nothing to merge: no write
                continue
            }
            // What is in [meanwhile] or was read since the start is newer than what is in [file], whatever the clock
            // says: [persist] never writes [file] while [meanwhile] is there.
            val (older, newer) = if (source == file) stored to before else before to stored
            pending = emptyList()
            (older.map { if (it.readOrder == 0L) it.copy(readOrder = -1) else it } + newer).forEach(::add)
            merged = true
        }
        if (merged || unread.isEmpty() && meanwhile.exists()) persist()
    }

    /** Null when [source] can't be read for the moment. */
    private fun load(source: File): List<AbsProgressUpdate>? = try {
        files.tracked(source) {
            if (source.exists()) json.decodeFromString<List<AbsProgressUpdate>>(source.readText()) else emptyList()
        }
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: Exception) {
        null
    }

    /**
     * [file] that has not been readable for [SET_ASIDE_AFTER] is moved to [asideDir], as for good it would stop every
     * flush (beads_adagio-nvm4). Its places stay there, not sent; those read since go on. True when it was moved.
     * ponytail: counted from the first failed read in this run, so a run shorter than that never sets it aside; keep
     * the time in a file if that turns out to matter.
     */
    private fun setAside(): Boolean {
        val since = unreadableSince ?: now().also { unreadableSince = it }
        if (now() - since < SET_ASIDE_AFTER) return false
        val aside = File(asideDir, "${file.name}.${now()}${SafeFiles.UNREADABLE}")
        return try {
            Files.move(file.toPath(), aside.toPath(), StandardCopyOption.ATOMIC_MOVE)
            DebugLogger.log(
                "Audiobook places: the unreadable queue file was set aside; ${pending.size} places read since are kept",
                DebugLogger.Category.PLAYER,
            )
            true
        } catch (e: Exception) {
            if (!setAsideFailed) {
                DebugLogger.log("Audiobook places: the unreadable queue file could not be set aside: ${e::class.simpleName}", DebugLogger.Category.PLAYER)
            }
            setAsideFailed = true
            false
        }
    }

    /**
     * A place hashed before beads_adagio-nvm4 (an MD5, with no salt) gets the salted hash of the account here whose
     * user it names on that server, or of [also], an account as it was before an edit; one no account matches keeps its
     * hash, held for no one, until it expires.
     */
    private fun rekey(also: Account? = null) {
        val old = pending.filter { it.owner?.user?.let(::isOldHash) == true }
        if (old.isEmpty()) return
        val stored = listOfNotNull(also) + accounts().filter { it.type is AccountType.Audiobookshelf }
        val rekeyed = pending.map { place ->
            if (place !in old) return@map place
            val account = stored.find { place.owner!!.user!! in oldHashes(it, place.libraryItemId) } ?: return@map place
            val user = owner(account, place.libraryItemId).user ?: return@map place
            place.copy(owner = place.owner!!.copy(user = user))
        }
        if (rekeyed != pending) {
            pending = rekeyed
            persist()
        }
    }

    /** The salted hash is 64 hex digits; the old one a UUID. */
    private fun isOldHash(user: String) = user.length == 36 && user.count { it == '-' } == 4

    /** What the old hash was for [account]'s user in [libraryItemId]: by the user ID or by the name. */
    private fun oldHashes(account: Account, libraryItemId: String): Set<String> {
        val abs = account.type as? AccountType.Audiobookshelf ?: return emptySet()
        return setOfNotNull(userOf(abs), abs.username?.let { "name ${it.lowercase()}" })
            .map { UUID.nameUUIDFromBytes("$libraryItemId ${account.server()} $it".toByteArray()).toString() }.toSet()
    }

    /** A place from a file, which the server or [pending] may have a newer one for. */
    private fun add(stored: AbsProgressUpdate) {
        if (stored.owner?.accountId == null) {
            if (stored !in pending) pending = pending + stored
        } else if (sent[sentKey(stored)]?.let { stored < it } != true) {
            replace(stored, kept = true)
        }
    }

    /**
     * Best-effort: a failed write must never break playback. It leaves the file as it was; the next one brings all.
     * Until [settled], all goes to [meanwhile], and once both are read [file] takes it in one step. So [meanwhile] is
     * never older than [file], whatever is killed or fails when. Nothing is written while [meanwhile] is not read.
     */
    private fun persist() {
        if (meanwhile in unread) return
        try {
            if (file in unread || meanwhile.exists()) {
                if (pending != inMeanwhile) {
                    files.write(meanwhile, json.encodeToString(pending).toByteArray())
                    inMeanwhile = pending
                }
                if (file !in unread) files.move(meanwhile, file)
            } else if (pending.isEmpty()) {
                files.delete(file)
            } else {
                files.write(file, json.encodeToString(pending).toByteArray())
            }
        } catch (e: Exception) {
            DebugLogger.log("Saving the audiobook places failed: ${e::class.simpleName}", DebugLogger.Category.PLAYER)
        }
    }

    // ---- Whose place it is (beads_adagio-10ev) -----------------------------

    /**
     * The stored account with [account]'s ID while it is the same user, else [account]: playback that started before
     * an edit of the address still has the account as it was then (beads_adagio-h0fp).
     */
    private fun current(account: Account): Account {
        val was = account.type as? AccountType.Audiobookshelf ?: return account
        val stored = accounts().find { it.id == account.id } ?: return account
        val now = stored.type as? AccountType.Audiobookshelf ?: return account
        return if (userOf(now) == userOf(was)) stored else account
    }

    /**
     * [account] as the owner of a place in [libraryItemId]. The item in the hash keeps it from being looked up in a
     * list, the salt from being tested against common names. Without the salt the place is held for the account only.
     */
    private fun owner(account: Account, libraryItemId: String) = PlaceOwner(
        accountId = account.id,
        user = (account.type as? AccountType.Audiobookshelf)?.let { userOf(it) }?.let { user ->
            key()?.let { key ->
                Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(key, "HmacSHA256"))
                    doFinal("$libraryItemId ${account.server()} $user".toByteArray()).joinToString("") { "%02x".format(it) }
                }
            }
        },
    )

    /** See [key]. Made when there is none, or a damaged one; null while one can't be read, or a new one stored. */
    private fun key(): ByteArray? = key ?: try {
        keyFile.takeIf { it.exists() }?.readBytes()?.takeIf { it.size == KEY_SIZE }
            ?: ByteArray(KEY_SIZE).also { SecureRandom().nextBytes(it) }.also { files.write(keyFile, it) }
    } catch (_: Exception) {
        null
    }?.also { key = it }

    /**
     * Who signed in, for the same user's account added again or on a new phone: the server's user ID, which every
     * Audiobookshelf sign-in names, also a single sign-on one; else the user name. Null: held for this account only.
     * [owner] adds the server: the same name or ID on another one is someone else (beads_adagio-h16b).
     */
    private fun userOf(abs: AccountType.Audiobookshelf): String? =
        listOfNotNull(abs.accessToken, abs.refreshToken).firstNotNullOfOrNull(::userIdIn)?.let { "id $it" }
            ?: abs.username?.let { "name ${it.lowercase()}" }

    /** [userOf] for any account: null for one that isn't Audiobookshelf, or whose user is not known. */
    internal fun userOf(account: Account): String? = (account.type as? AccountType.Audiobookshelf)?.let { userOf(it) }

    /** The `userId` in a sign-in token's payload; its signature is not checked: the token is the app's own. */
    private fun userIdIn(token: String): String? = runCatching {
        val payload = String(Base64.getUrlDecoder().decode(token.split('.')[1].trimEnd('=')))
        json.parseToJsonElement(payload).jsonObject["userId"]?.jsonPrimitive?.takeIf { it.isString }?.content?.ifBlank { null }
    }.getOrNull()

    /**
     * Whether [who] may send this place or go on from it; both need the item on their server as well.
     *  - The same account, unless it was changed to another user since.
     *  - The same user's place on that server, from another account of theirs, also one that is gone (deleted and
     *    added again, or a new phone): the newest one is theirs on either (beads_adagio-e9h7).
     *  - A place queued by an older version doesn't say whose it is. It is [who]'s unless another account is on the same
     *    host, on any port or path, as that may be the same server behind a proxy: then it could be another person's,
     *    so it is kept but goes to neither. Holding back is safe; sending to the wrong one loses a place.
     *    ponytail: compares host names, so two people on one server under two host names are not told apart.
     */
    private fun AbsProgressUpdate.isFor(who: PlaceOwner): Boolean {
        val id = owner?.accountId
        if (id == who.accountId) return owner?.user == null || who.user == null || owner.user == who.user
        val stored = accounts()
        val account = stored.find { it.id == who.accountId } ?: return false
        if (id != null) return owner?.user != null && owner.user == who.user
        val marks = owner?.notFor.orEmpty()
        return who.accountId !in marks && account.serverMark(libraryItemId) !in marks &&
            stored.none { it.id != account.id && it.host() == account.host() }
    }

    /** Stands for this account's server in a mark on a place in [libraryItemId]; hashed, as the file holds no address. */
    private fun Account.serverMark(libraryItemId: String) =
        UUID.nameUUIDFromBytes("$libraryItemId ${server()}".toByteArray()).toString()

    /**
     * [accountId]'s server, as a mark on this place: that outlives removing the account and adding it again, which
     * gives it a new ID (beads_adagio-a7to). Its ID while it is not stored, as older versions marked them.
     */
    private fun AbsProgressUpdate.mark(accountId: String) =
        accounts().find { it.id == accountId }?.serverMark(libraryItemId) ?: accountId

    /**
     * The server as typed in, with the host name in any case and with or without a dot at its end, its scheme's port
     * or a slash at the end: host, port and path, as two servers can be on one machine (beads_adagio-e9h7). An edit
     * of it moves the account's places along, see [accountEdited].
     * Known limits: http and https on their own ports count as one server; a query in the address is left out.
     */
    private fun Account.server() = (type as? AccountType.Audiobookshelf)?.let { abs ->
        abs.host.toHttpUrlOrNull()?.let { url ->
            val host = if (':' in url.host) "[${url.host}]" else url.host.trimEnd('.') // IPv6: its port stays apart
            val port = url.port.takeIf { it != HttpUrl.defaultPort(url.scheme) }?.let { ":$it" }.orEmpty()
            host + port + url.encodedPath.trimEnd('/')
        } ?: ""
    }

    /** Only the host name, for holding back an old place: a wider match only keeps places waiting. */
    private fun Account.host() = (type as? AccountType.Audiobookshelf)?.let { it.host.toHttpUrlOrNull()?.host?.trimEnd('.') ?: "" }

    private fun record(update: AbsProgressUpdate, kept: Boolean) {
        val before = pending
        replace(update, kept)
        if (pending != before) persist()
    }

    /**
     * Puts [update] in the place of its owner's older ones, if it is to be [kept] and none is newer. Also those of the
     * same user on that server from another account, see [isFor]: the newest one wins (beads_adagio-e9h7).
     */
    private fun replace(update: AbsProgressUpdate, kept: Boolean) {
        val who = update.owner ?: return
        val (own, others) = pending.partition { it.sameItemAs(update) && it.isFor(who) }
        val newer = own.filter { it > update }
        pending = others.map { if (it.sameItemAs(update)) it.notFor(who) else it } + newer +
            listOfNotNull(update.takeIf { kept && newer.isEmpty() })
    }

    /** [who] has a newer place: if it ever turns out that this one could only be theirs, it must not set them back. */
    private fun AbsProgressUpdate.notFor(who: PlaceOwner): AbsProgressUpdate {
        if (owner?.accountId != null || who.accountId == null) return this
        return copy(owner = PlaceOwner(notFor = owner?.notFor.orEmpty() + mark(who.accountId)))
    }

    /**
     * Adds [update], read with [account], deduping to one entry per account and `(libraryItemId, episodeId)`
     * and keeping the newest entry
     * (a stale update never replaces a newer queued one).
     */
    fun enqueue(update: AbsProgressUpdate, account: Account) {
        synchronized(lock) {
            // In the lock: an edit moving the places meanwhile would miss it (beads_adagio-h0fp).
            val own = update.copy(owner = owner(current(account), update.libraryItemId))
            if (own.fromBeforeDeletion) return
            read()
            sent[sentKey(own)]?.let { if (own < it) return }
            record(own, kept = true)
        }
    }

    /**
     * [account]'s server has [update]: an older one, queued or still to come, must not rewind it. While a file is not
     * read, it is kept as a marker that stops older places but is never sent: the server takes any place it gets,
     * so sending it again would set back a newer one from another device (beads_adagio-h16b).
     */
    fun synced(update: AbsProgressUpdate, account: Account) {
        synchronized(lock) {
            val own = update.copy(owner = owner(current(account), update.libraryItemId))
            if (own.fromBeforeDeletion) return
            read()
            noteSent(own)
            // Kept while there may be an older one in a file: after a restart that one would be sent.
            record(own.copy(onServer = true), kept = !settled)
        }
    }

    /**
     * The queued (not yet flushed) global position for a book/episode that is opened with [account], or null
     * when nothing is queued for it — resume precedence level 2 (bead .1.5).
     */
    fun pendingPosition(account: Account, libraryItemId: String, episodeId: String? = null): Double? =
        pendingPlace(account, libraryItemId, episodeId)?.currentTime

    /** [pendingPosition] with the time it was read ([AbsProgressUpdate.lastUpdate]). */
    fun pendingPlace(account: Account, libraryItemId: String, episodeId: String? = null): AbsProgressUpdate? {
        return synchronized(lock) {
            val who = owner(current(account), libraryItemId)
            read()
            pending.filter { it.libraryItemId == libraryItemId && it.episodeId == episodeId && it.isFor(who) }.maxOrNull()
        }?.takeUnless { it.onServer }
    }

    /**
     * [before] was edited to [after]: when only its address changed, its places go along with it, or they would wait
     * for the old address forever (beads_adagio-ousq). So do the same user's places from an account that is gone
     * (beads_adagio-h0fp); another account still on the old address keeps its own. Another user doesn't get them. An
     * old place that the old server had a newer one for stays marked for the new one as well. Call once [after] is
     * stored. No wait for a flush to the old address: what it sent comes off however its owner changed, see [send].
     * ponytail: places in a file that can't be read at the moment stay with the old address.
     */
    fun accountEdited(before: Account, after: Account) {
        val was = before.type as? AccountType.Audiobookshelf ?: return
        val now = after.type as? AccountType.Audiobookshelf ?: return
        // No user known: they are held for the account's ID, which stays.
        if (before.server() == after.server() || userOf(was) == null || userOf(was) != userOf(now)) return
        synchronized(lock) {
            // Old hashes by the old address too: this may be the first use since they were written.
            readFiles()
            rekey(also = before)
            // Copied, not moved: another account of the user may still be on the old address.
            sent.values.filter { it.owner?.user == owner(before, it.libraryItemId).user }
                .forEach { noteSent(it.copy(owner = owner(after, it.libraryItemId))) }
            val moved = pending.map { it.movedTo(before, after).alsoMarkedFor(before, after) }
            if (moved != pending) {
                pending = moved
                persist()
            }
        }
    }

    /** [after]'s, when it was [before]'s or that user's from an account that is gone. */
    private fun AbsProgressUpdate.movedTo(before: Account, after: Account): AbsProgressUpdate {
        val id = owner?.accountId ?: return this
        val user = owner?.user ?: return this
        if (user != owner(before, libraryItemId).user) return this
        if (id != after.id && accounts().any { it.id == id }) return this
        return copy(owner = owner(after, libraryItemId))
    }

    /** A place whose owner is not known, held from [before]'s server, is held from [after]'s as well. */
    private fun AbsProgressUpdate.alsoMarkedFor(before: Account, after: Account): AbsProgressUpdate {
        val marks = owner?.notFor.orEmpty()
        if (owner?.accountId != null || before.serverMark(libraryItemId) !in marks) return this
        return copy(owner = owner?.copy(notFor = marks + after.serverMark(libraryItemId)))
    }

    /**
     * The user, else the account, whose ID an edit keeps: whose flushes take turns. Not by server: an edit changes that.
     * ponytail: the same user on two unrelated servers take turns too, which only delays one.
     */
    private fun flushKey(account: Account) =
        (account.type as? AccountType.Audiobookshelf)?.let(::userOf) ?: account.id

    /** Older than [EXPIRES_AFTER]. */
    private fun AbsProgressUpdate.expired() = lastUpdate < now() - EXPIRES_AFTER

    /** Whether an account here other than [but] may take this place. */
    private fun AbsProgressUpdate.takenByAnother(but: Account? = null) =
        accounts().any { it.id != but?.id && isFor(owner(it, libraryItemId)) }

    /** Current queue contents (immutable snapshot). */
    fun snapshot(): List<AbsProgressUpdate> = synchronized(lock) { read(); pending }

    val isEmpty: Boolean get() = snapshot().isEmpty()

    /**
     * Sends [account]'s entries in one batch request through its [api]. On success (2xx) removes
     * ONLY the entries that were in the sent snapshot — anything enqueued
     * during the in-flight request survives. On any failure the whole queue is
     * kept for the next attempt. Returns whether all of the account's entries made it
     * to the server (trivially true when it has none).
     */
    suspend fun flush(api: AudiobookshelfApi, account: Account): Boolean =
        flushes.computeIfAbsent(flushKey(account)) { Mutex() }.withLock { send(api, account) }

    private suspend fun send(api: AudiobookshelfApi, account: Account): Boolean {
        val own = synchronized(lock) {
            read()
            // Sent and cleared now, a newer place would be forgotten when an older one in a file can be read.
            if (!settled) return false
            // Without the salt the account's places would not be told from those of the user it had before.
            if ((account.type as? AccountType.Audiobookshelf)?.let(::userOf) != null && key() == null) return false
            // All is read now, and the markers stopped what they had to: [sent] takes over.
            val markers = pending.filter { it.onServer }
            markers.forEach(::noteSent)
            // Marks by account ID, also an older version's, become the server's while the account is stored.
            val marked = (pending - markers.toSet()).map { place ->
                val owner = place.owner?.takeIf { it.notFor.isNotEmpty() } ?: return@map place
                place.copy(owner = owner.copy(notFor = owner.notFor.map { place.mark(it) }.toSet()))
            }
            // Old ones no account here may take go. Not before the accounts are read: then none would seem to.
            val kept = if (accounts().isEmpty()) marked else marked.filterNot { it.expired() && !it.takenByAnother() }
            if (kept != pending) {
                pending = kept
                persist()
            }
            pending.filter { it.isFor(owner(account, it.libraryItemId)) }
        }
        if (own.isEmpty()) return true
        // Items this flush was told are missing; a miss from an earlier flush drops nothing.
        val missing = mutableSetOf<String>()
        var shown = false
        return try {
            // The batch request is answered with 200 also for an item the server doesn't have.
            val known = own.map { it.libraryItemId }.distinct().filter { hasItem(api, account, it, missing) }
            val done = own.filter { it.libraryItemId in known }
            // A wrong path or a proxy reloading answers 404 for all: then the misses are not believed, now or later.
            shown = known.isNotEmpty() || missing.isNotEmpty() && runCatching { api.getMe() }.isSuccess
            // An old place for an item its server no longer has can never be sent, unless it may be another's.
            val gone = own.filter { it.libraryItemId in missing && it.expired() }
            if (gone.isNotEmpty() && shown) synchronized(lock) {
                val dropped = gone.filterNot { it.takenByAnother(but = account) }.toSet()
                if (pending.any { it in dropped }) {
                    pending = pending.filterNot { it in dropped }
                    persist()
                }
            }
            if (done.isEmpty()) return false
            // A place the server has newer progress for, from another device, is dropped, not sent (beads_adagio-u5bp),
            // whichever run saved it (beads_adagio-buy2, parity-4vw). A session sync is stamped with the server's clock,
            // so this app's own older one landing late looks newer (kpl5): one this app sent this run doesn't count.
            // A failed read throws, as [hasItem] does: the flush stops and every place is kept.
            val (checked, older) = done.groupBy { it.libraryItemId to it.episodeId }.map { (_, places) -> places.max() }
                .partition { place -> api.getProgress(place.libraryItemId, place.episodeId)?.newerThan(place, account) != true }
            // A newer place the server took during the checks, from a live sync: an older one must not set it back
            // (beads_adagio-o5c3, as enqueue checks [sent]).
            val batch = synchronized(lock) {
                checked.filterNot { place -> sent[sentKey(place.copy(owner = owner(current(account), place.libraryItemId)))]?.let { place < it } == true }
            }
            if (batch.isNotEmpty()) {
                batch.forEach { sending(it, account) }
                api.batchUpdateProgress(batch)
            }
            if (older.isNotEmpty()) {
                DebugLogger.log("Audiobook places: ${older.size} dropped, the server has newer progress", DebugLogger.Category.PLAYER)
            }
            synchronized(lock) {
                // Also under the account as stored by now: its address may have been edited meanwhile (beads_adagio-h0fp).
                val asStored = current(account)
                batch.filterNot { it.fromBeforeDeletion }.forEach { place ->
                    listOf(account, asStored).forEach { noteSent(place.copy(owner = owner(it, place.libraryItemId))) }
                }
                // Whoever owns them by now, see [accountEdited]. Those of [older] too: the server has newer ones.
                val sentPlaces = done.map { it.copy(owner = null) }.toSet()
                pending = pending.filterNot { it.copy(owner = null) in sentPlaces }
                persist()
            }
            done.size == own.size
        } catch (_: Exception) {
            false
        } finally {
            if (!shown) missing.forEach { itemsMissing -= account.asked(it) }
        }
    }

    /**
     * Whether [account]'s server has item [id], asked once this run, and when it was missing again only after
     * [ASK_AGAIN_AFTER] (beads_adagio-nvm4). Throws when the server can't be reached or answers with a 5xx, so
     * that the flush stops and not every item waits for it in vain. An item it answers missing for is added to [missing].
     */
    private suspend fun hasItem(api: AudiobookshelfApi, account: Account, id: String, missing: MutableSet<String>): Boolean {
        val asked = account.asked(id)
        if (asked in itemsThere) return true
        itemsMissing[asked]?.let { if (now() - it < ASK_AGAIN_AFTER) return false }
        return api.hasItem(id).also { there ->
            if (there) itemsThere += asked
            if (there) itemsMissing -= asked else itemsMissing[asked] = now()
            if (!there) missing += id
        }
    }

    private fun Account.asked(id: String) = "${this.id} ${server()} $id"

    private fun AbsProgressUpdate.sameItemAs(other: AbsProgressUpdate): Boolean =
        libraryItemId == other.libraryItemId && episodeId == other.episodeId

    companion object {
        /** A place that can't be sent is dropped once it is this old (beads_adagio-nvm4). */
        const val EXPIRES_AFTER = 90L * 24 * 60 * 60 * 1000

        /** How long a server's "no such item" holds before it is asked again. */
        const val ASK_AGAIN_AFTER = 60L * 60 * 1000

        /** How long [file] stays unreadable before it is set aside. */
        const val SET_ASIDE_AFTER = 10L * 60 * 1000

        private const val KEY_SIZE = 32
    }
}
