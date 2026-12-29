package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.sortedByName
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.model.epgKey
import com.adagiostream.android.model.sharedGuideId
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.LovedTrack
import com.adagiostream.android.model.ChannelGroupingMode
import com.adagiostream.android.model.SXMMetadataSource
import com.adagiostream.android.model.SxmChannelGroupPolicy
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.model.ESPNGameInfo
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.metadata.SxmAdHold
import com.adagiostream.android.service.parsing.EPGParser
import com.adagiostream.android.service.parsing.M3UParser
import com.adagiostream.android.service.parsing.XtreamCodesApi
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.persistence.AccountStorageException
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.persistence.OLD_FAVORITE
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.persistence.exportedFavoriteName
import com.adagiostream.android.service.persistence.favoriteId
import com.adagiostream.android.service.persistence.oldFavoriteAddressHash
import com.adagiostream.android.service.persistence.oldFavoriteHash
import com.adagiostream.android.service.persistence.oldFavoriteIndex
import com.adagiostream.android.service.persistence.sha256
import com.adagiostream.android.service.persistence.unreadableMessage
import com.adagiostream.android.service.player.CoverProvider
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.util.moveWithin
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AccountManager @Inject constructor(
    private val persistenceService: PersistenceService,
    private val client: OkHttpClient,
    private val sxmMetadataService: SXMMetadataService,
    private val espnScoreService: ESPNScoreService,
    private val customPlaylistManager: CustomPlaylistManager,
    private val audiobookDownloads: AudiobookDownloadActions,
    /** Queued audiobook places, which follow an account's edited address. Lazy: the queue reads the accounts. */
    private val bookPlaces: dagger.Lazy<ABSProgressSyncQueue>,
) : AccountRepository {
    companion object {
        /** How a favourite was saved before beads_adagio-bxtw. The address can hold the login. */
        private fun oldFavoriteKey(channel: Channel) = "${channel.storedName}|${channel.streamURL}"

        /**
         * What an old key of [channel] can be, as written: its address as it is, or decoded, as the login was typed
         * before Xtream addresses encoded it (beads_adagio-bxtw). Old keys are never decoded: a login can hold "%41".
         */
        private fun oldKeys(channel: Channel): Set<String> = oldAddresses(channel).mapTo(LinkedHashSet()) { "${channel.storedName}|$it" }

        /** The addresses of [channel]'s [oldKeys]. */
        private fun oldAddresses(channel: Channel): Set<String> {
            val decoded = runCatching { java.net.URLDecoder.decode(channel.streamURL.replace("+", "%2B"), "UTF-8") }
            return setOfNotNull(channel.streamURL, decoded.getOrNull())
        }

        /**
         * What finds an account's [channel] again when the account is added anew with another ID (after a device
         * transfer, or deleted and added again: parity-1wr): the server's host, a hash of the [login] salted with the
         * host, the ID sent and the name. Never the login itself. Null for a playlist entry.
         */
        internal fun channelFinder(
            channel: Channel,
            login: String?,
            hash: (host: String, login: String) -> String = ::loginHash,
        ): String? {
            val account = channel.accountId ?: return null
            val host = channel.streamURL.toHttpUrlOrNull()?.host.orEmpty()
            val user = login?.let { hash(host, it) }.orEmpty()
            return listOf(host, user, channel.id.removePrefix("$account:"), channel.storedName.replace('\n', ' ')).joinToString("\n")
        }

        private fun loginHash(host: String, login: String): String {
            val bytes = java.security.MessageDigest.getInstance("SHA-256").digest("$host\u0000$login".toByteArray())
            val hex = "0123456789abcdef"
            return buildString(bytes.size * 2) { bytes.forEach { append(hex[(it.toInt() shr 4) and 15]).append(hex[it.toInt() and 15]) } }
        }

        /** Of an [account]: what tells its login from others on the server. Only ever hashed ([channelFinder]). */
        internal fun loginOf(account: Account): String? = when (val type = account.type) {
            is AccountType.XtreamCodes -> type.username
            // No user name: the playlist's address, without a password, which can change.
            is AccountType.M3U -> type.url.toHttpUrlOrNull()?.newBuilder()?.password("")
                ?.removeAllQueryParameters("password")?.build()?.toString() ?: type.url
            else -> null
        }

        /**
         * A stored favourite, in lines: the channel ID ([favoriteId]); for an account's channel its [channelFinder]
         * (four lines); then the IDs it had before it was matched again, and "!<account ID>" for each account that
         * was there when its own was deleted: those never get it (B1).
         */
        private fun favoriteEntry(id: String, finder: String?, formerIds: List<String> = emptyList()) =
            (listOfNotNull(id, finder) + formerIds).joinToString("\n")

        private fun entryFinder(entry: String): String? =
            entry.split('\n').takeIf { it.size >= 5 }?.subList(1, 5)?.joinToString("\n")

        private fun formerIds(entry: String): List<String> = entry.split('\n').drop(5).filterNot { it.startsWith('!') }

        private fun accountsBefore(entry: String): Set<String> =
            entry.split('\n').drop(5).filter { it.startsWith('!') }.mapTo(HashSet()) { it.drop(1) }

        /** [entry], which no account of [accountIds] may get when matched again. */
        private fun notFor(entry: String, accountIds: Collection<String>): String {
            val before = accountsBefore(entry)
            return (listOf(entry) + accountIds.filter { it !in before }.map { "!$it" }).joinToString("\n")
        }

        /**
         * [entries] whose account is not one of [accountIds] go to the one channel of [channels] with their
         * [channelFinder] (by [finderOf]), keeping their old ID as a former one, of an account added since theirs
         * went ([notFor]). Never a guess between two: else they stay, hidden. Nothing is worked out while every
         * entry's account is there, which is the usual case: this runs on Main.
         *
         * parity-z8d, as iOS: an account takes back the favourites of one deleted account only. The one it took
         * before (its entries' former IDs), else the earliest deleted of those no account has taken: one deleted
         * while another was there is marked "!" for it ([keepFavoritesFromAccountsHere]). The others' get "!" for
         * it, so they stay for a later re-add. ponytail: with no marks between them (deleted before B1), the first
         * in the list goes first; iOS goes by when the accounts were made, which Android does not keep.
         */
        internal fun rematchFavorites(
            entries: List<String>,
            accountIds: Set<String>,
            channels: List<Channel>,
            finderOf: (Channel) -> String?,
            unsure: (Channel) -> Boolean = { false },
        ): List<String> {
            fun accountOf(entry: String) = favoriteId(entry).substringBefore(':')
            fun isGone(entry: String) = entryFinder(entry) != null && accountOf(entry) !in accountIds
            if (entries.none(::isGone)) return entries
            val byFinder = channels.mapNotNull { channel -> finderOf(channel)?.let { it to channel } }.groupBy({ it.first }, { it.second })
            val targets = entries.map { entry ->
                if (!isGone(entry)) return@map null
                val before = accountsBefore(entry)
                byFinder[entryFinder(entry)]?.filter { it.accountId !in before }?.singleOrNull()?.takeUnless(unsure)
            }
            // Deleted account → the account here that took its favourites back.
            val takenBy = HashMap<String, String>()
            entries.filterNot(::isGone).forEach { entry -> formerIds(entry).forEach { takenBy[it.substringBefore(':')] = accountOf(entry) } }
            val goneAccounts = entries.filter(::isGone).groupBy(::accountOf).mapValues { (_, own) -> own.flatMapTo(HashSet(), ::accountsBefore) }
            val firstAt = entries.withIndex().reversed().associate { (i, entry) -> accountOf(entry) to i }
            val takes = HashMap<String, Set<String>>() // account here → the deleted accounts it may take from
            val sought = entries.indices.groupBy({ targets[it]?.accountId }, { accountOf(entries[it]) })
            sought.forEach { (here, from) ->
                if (here == null) return@forEach
                val taken = takenBy.filterValues { it == here }.keys
                takes[here] = taken.ifEmpty {
                    val free = from.distinct().filter { it !in takenBy }
                    setOfNotNull(free.minWithOrNull(compareBy({ gone -> free.count { gone in goneAccounts[it].orEmpty() } }, { firstAt[it] })))
                }
            }
            return entries.mapIndexed { i, entry ->
                val channel = targets[i]
                val gone = accountOf(entry)
                when {
                    channel != null && gone in takes[channel.accountId].orEmpty() ->
                        favoriteEntry(channel.id, entryFinder(entry), formerIds(entry) + favoriteId(entry))
                    // Not for the accounts that took another deleted account's.
                    isGone(entry) -> notFor(entry, takes.filter { (here, from) -> gone !in from && gone in sought[here].orEmpty() }.keys)
                    else -> entry
                }
            }.distinctBy(::favoriteId)
        }

        /**
         * [ids] with each [OLD_FAVORITE] entry, which stands for entry N of [old], replaced in its place by the
         * [channels] with that `name|stream address` ([oldKeys], or one of [copyKeys]: a channel ID to the keys of its
         * copies), when they are of one account; copies in the user's playlists go with them, as they were favourites
         * too (as their channel, when they are a copy of one). Else
         * it stays, hidden, to be matched at a later load: never guess between accounts (PR #119). The address holds
         * the login, so it does tell accounts with other logins apart. Nor when one could be of an account that failed
         * to load ([unsure]). [old] entries are matched by [oldFavoriteHash]. One no channel has (the provider renamed
         * it since: ubwe) is matched by its address alone ([oldFavoriteAddressHash]) when exactly one channel has it,
         * so of one account, and no channel of that account has its name; the address holds the login and stream ID.
         */
        internal fun matchOldFavorites(
            ids: List<String>,
            old: List<String>,
            channels: List<Channel>,
            finderOf: (Channel) -> String? = { null },
            copyKeys: Map<String, Set<String>> = emptyMap(),
            unsure: (Channel) -> Boolean = { false },
        ): List<String> {
            if (ids.none { oldFavoriteIndex(it) != null }) return ids
            val byKey = HashMap<String, MutableSet<Channel>>()
            channels.forEach { channel ->
                (oldKeys(channel) + copyKeys[channel.id].orEmpty()).forEach { byKey.getOrPut(oldFavoriteHash(it)) { LinkedHashSet() } += channel }
            }
            val names = channels.mapTo(HashSet()) { it.accountId to it.storedName }
            val byAddress = HashMap<String, MutableSet<Channel>>()
            channels.forEach { channel -> oldAddresses(channel).forEach { byAddress.getOrPut(sha256(it)) { LinkedHashSet() } += channel } }
            val matched = mutableListOf<String>()
            for (id in ids) {
                val entry = oldFavoriteIndex(id)?.let(old::getOrNull)?.ifEmpty { null }
                val found = entry?.let { byKey[oldFavoriteHash(it)] }
                    ?: entry?.let(::oldFavoriteAddressHash)?.let(byAddress::get)?.takeIf { only ->
                        // Not when its account still has a channel by the saved name: the stream IDs moved, no rename.
                        only.distinctBy { it.id }.size == 1 && (only.first().accountId to exportedFavoriteName(entry)) !in names
                    }
                if (found == null || found.mapNotNullTo(HashSet()) { it.accountId }.size > 1 || found.any(unsure)) matched += id
                else found.mapTo(matched) { favoriteEntry(it.id, finderOf(it)) }
            }
            return matched.distinctBy(::favoriteId)
        }

        /** [short] wins over every programme it overlaps (a changed start counts); the rest of [full] stays. */
        internal fun mergeShortGuide(full: List<EPGEntry>, short: List<EPGEntry>): List<EPGEntry> =
            (full.filter { old -> short.none { it.start < old.end && old.start < it.end } } + short).sortedBy { it.start }

        /**
         * [full] with the short guides on top, as iOS overlayShortGuides. [shorts] come in account list order.
         * 1. Shared entries: only the [owners] account (the first with a full guide for the id) updates one; where no
         *    full guide has the id, the first short guide creates it.
         * 2. Each account's own entry: its short guide over its full guide, or over the shared entry if it has none.
         */
        private fun overlayShortGuides(
            full: Map<String, List<EPGEntry>>,
            owners: Map<String, String>,
            shorts: List<ShortGuide>,
        ): Map<String, List<EPGEntry>> {
            val merged = full.toMutableMap()
            for ((channel, entries) in shorts) {
                val shared = channel.sharedGuideId ?: continue
                if (shared !in merged || owners[shared] == channel.accountId) {
                    merged[shared] = mergeShortGuide(merged[shared].orEmpty(), entries)
                }
            }
            for ((channel, entries) in shorts) {
                merged[channel.epgKey()] = mergeShortGuide(merged.epgFor(channel).orEmpty(), entries)
            }
            return merged
        }

        // "All groups shown" also covers the groups of an account that isn't loaded, whose names are not
        // known. When it turns into a list of names, the list gets an entry for each such account, and the
        // hidden names, until the account is back (as on iOS). The NUL keeps both apart from real group names;
        // older versions read them as groups that don't exist.
        private const val ALL_SHOWN_MARKER = "\u0000all-shown:" // + account id
        private const val HIDDEN_MARKER = "\u0000hidden:" // + group name

        /**
         * Whether [title] is just the stream URL's last path component (e.g.
         * "20998.ts") — beads_adagio-59p.3.5. On Android track titles only
         * enter now-playing metadata from the metadata APIs (libVLC/Media3
         * stream meta is never read into [trackMetadata]), so this leak can't
         * currently happen here — the guard sits at the single choke point
         * anyway because it's cheap and the iOS player did leak exactly this.
         */
        fun isStreamUrlFilename(title: String, streamUrl: String): Boolean {
            val path = streamUrl
                .substringAfter("://", streamUrl)
                .substringAfter('/', missingDelimiterValue = "")
                .substringBefore('?')
                .substringBefore('#')
            val lastComponent = path.trimEnd('/').substringAfterLast('/')
            return lastComponent.isNotEmpty() && title.trim().equals(lastComponent, ignoreCase = true)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val m3uParser = M3UParser(client)
    private val xtreamApi = XtreamCodesApi(client)
    private val epgParser = EPGParser(client)

    private val _accounts = MutableStateFlow<List<Account>>(emptyList())
    override val accounts: StateFlow<List<Account>> = _accounts.asStateFlow()
    private val _knownAccounts = MutableStateFlow<List<Account>?>(null)
    /** [accounts] once read, or null while they are unread or can't be read; only a list can say an account is gone (0q85). */
    val knownAccounts: StateFlow<List<Account>?> = _knownAccounts.asStateFlow()

    private val _accountsError = MutableStateFlow<String?>(null)
    /** Why the stored accounts could not be read, or the last toggle or delete not saved; shown with the account lists. */
    val accountsError: StateFlow<String?> = _accountsError.asStateFlow()
    private val _unreadableAccountsError = MutableStateFlow<String?>(null)
    /** Only why the stored accounts can't be read: for screens that don't change accounts, such as Manage Groups. */
    val unreadableAccountsError: StateFlow<String?> = _unreadableAccountsError.asStateFlow()

    private val _renamedChannelIds = MutableStateFlow<Map<String, String>>(emptyMap())
    /**
     * beads_adagio-fgnl: the legacy channel IDs of the last load that migrated and their new ones, for what holds
     * a channel ID in memory, such as the settings screen. Set before the channels are published.
     */
    val renamedChannelIds: StateFlow<Map<String, String>> = _renamedChannelIds.asStateFlow()

    /** beads_adagio-fgnl: a channel ID read before the migration, as it is now (iOS movedIDs). */
    fun channelId(saved: String): String = _renamedChannelIds.value[saved] ?: saved

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    /** Every channel that isn't hidden, in account order, then those of the user's own playlists (iOS: `visibleChannels`). */
    val visibleChannels: List<Channel>
        get() = (_channels.value.filter { isGroupEnabled(it.group) } + customChannels()).distinctBy { it.id }

    /** Hidden ones too: every channel that can be resumed. */
    val allChannels: List<Channel>
        get() = _channels.value + customChannels()

    /** The channels of every account that is on and loaded, then those of the user's own playlists. Hidden ones too. */
    val channelsOfEveryAccount: List<Channel>
        get() = rawProviderChannels + customChannels()

    /** An account was deleted, or with null everything: whoever kept channels must drop them. */
    var onChannelsGone: (accountId: String?) -> Unit = {}

    /** What next and previous step through after [channel] when nobody chose it in a list (parity-t68.58). */
    fun listWithoutTap(channel: Channel): List<Channel> =
        visibleChannels.takeIf { shown -> shown.any { it.id == channel.id } }
            ?: _channels.value.filter { it.group == channel.group } // in a hidden group

    private val _groups = MutableStateFlow<List<ChannelGroup>>(emptyList())
    val groups: StateFlow<List<ChannelGroup>> = _groups.asStateFlow()

    /**
     * What Live and the Guide list: [groups], then the custom playlist groups. Same name = one group
     * (as on iOS), because the name is the list and expand key. Hiding a group hides only the provider's channels;
     * the custom ones stay under that name.
     */
    private val _groupsWithCustom = MutableStateFlow<List<ChannelGroup>>(emptyList())
    val groupsWithCustom: StateFlow<List<ChannelGroup>> = _groupsWithCustom.asStateFlow()

    /** parity-c9i: the car's groups, as CarPlay: [groupsWithCustom] by real group, whatever the Live grouping. */
    private val _carGroups = MutableStateFlow<List<ChannelGroup>>(emptyList())
    val carGroups: StateFlow<List<ChannelGroup>> = _carGroups.asStateFlow()

    /** Provider channels (the ones hiding affects) per [allGroupNames] entry, hidden groups included. */
    private val _groupChannelCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val groupChannelCounts: StateFlow<Map<String, Int>> = _groupChannelCounts.asStateFlow()

    /** Custom playlist channels per group name. Hiding never hides them (parity-t68.49). */
    private val _customGroupChannelCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val customGroupChannelCounts: StateFlow<Map<String, Int>> = _customGroupChannelCounts.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /**
     * beads_adagio-6xcy: true while a load waits on the retry of accounts that failed. [channels] then holds the others'
     * only; it is set to the full list before this turns false.
     */
    private val _accountsRetrying = MutableStateFlow(false)
    val accountsRetrying: StateFlow<Boolean> = _accountsRetrying.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * The first enabled account's load error in list order ("Failed to load <name>: <fixed wording>", no address
     * or login), null when none failed. Unlike [error], set even when other accounts loaded.
     */
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    /**
     * parity-2mr: every enabled account whose load failed, after its retry, as "<name>: <fixed wording>" (no address,
     * login or server text), in list order. For the banner above Live when others loaded.
     */
    private val _failedAccountErrors = MutableStateFlow<List<String>>(emptyList())
    val failedAccountErrors: StateFlow<List<String>> = _failedAccountErrors.asStateFlow()

    /** The pause before an account's failed load is tried again (iOS: 2 s). Tests shorten it. */
    @Volatile internal var channelRetryDelayMs = 2_000L

    private val _epgEntries = MutableStateFlow<Map<String, List<EPGEntry>>>(emptyMap())
    val epgEntries: StateFlow<Map<String, List<EPGEntry>>> = _epgEntries.asStateFlow()

    // Account that supplied each shared (bare-id) EPG entry, so only it can refresh that entry.
    private var sharedEpgOwner = mapOf<String, String>()
    // Full guides only; epgEntries is this with the short guides on top.
    private var fullEpg = mapOf<String, List<EPGEntry>>()
    // On-demand short guides since the last full load, by epgKey.
    private val shortEpg = linkedMapOf<String, ShortGuide>()
    private var shortEpgExpiry: Job? = null
    private val epgPublishMutex = Mutex()
    private data class ShortGuide(val channel: Channel, val entries: List<EPGEntry>, val type: AccountType)
    // Last good guide per account with the details it was downloaded for (iOS epgByProvider).
    private val epgByAccount = mutableMapOf<String, Pair<AccountType, Map<String, List<EPGEntry>>>>()

    private val _trackMetadata = MutableStateFlow<Map<String, TrackMetadata>>(emptyMap())
    val trackMetadata: StateFlow<Map<String, TrackMetadata>> = _trackMetadata.asStateFlow()
    private var trackMetadataJob: Job? = null

    /**
     * The channel now-playing polling was last asked to track — kept even when
     * it has no station mapping yet, so a late station-list success can attach
     * metadata to it retroactively (beads_adagio-59p.3.4).
     */
    private var currentMetadataChannel: Channel? = null

    /**
     * Live app settings, exposed for consumers that compose now-playing
     * metadata (e.g. the prefer-live-scores gate in VLCSessionPlayer,
     * beads_adagio-59p.3.3).
     */
    val appSettings: StateFlow<AppSettings> get() = persistenceService.settings

    // Feed metadata keyed by XM slug — used for channel list subtitles
    private val _feedMetadata = MutableStateFlow<Map<String, TrackMetadata>>(emptyMap())
    val feedMetadata: StateFlow<Map<String, TrackMetadata>> = _feedMetadata.asStateFlow()
    private var feedJob: Job? = null
    private var sxmRuntimeGeneration = 0
    /** Injectable clock for the ad-hold limit (beads_adagio-ir7.5). */
    internal var clock: () -> Long = System::currentTimeMillis
    /** Where the guide map is rebuilt: copying it for tens of thousands of channels must not block the screen. */
    internal var epgDispatcher: CoroutineDispatcher = Dispatchers.Default

    /**
     * Last time the poll or the feed returned a real track, by app channel ID.
     * Bounds the poll's talk-channel ad hold to [SxmAdHold.AD_HOLD_LIMIT_MS].
     */
    private val lastRealSeen = mutableMapOf<String, Long>()

    /**
     * Written only by the feed. The feed holds its own last row, so its hold
     * ages by that row, not by poll refreshes — otherwise a failing or
     * ad-only feed re-publishes an hours-old row (beads_adagio-ir7.6).
     */
    private val feedLastRealSeen = mutableMapOf<String, Long>()

    private val _rawChannelGroupInventory =
        MutableStateFlow<RawChannelGroupInventory>(RawChannelGroupInventory.Loading)
    val rawChannelGroupInventory: StateFlow<RawChannelGroupInventory> =
        _rawChannelGroupInventory.asStateFlow()

    private val _sxmChannelGroups = MutableStateFlow<Set<String>?>(null)
    val sxmChannelGroups: StateFlow<Set<String>?> = _sxmChannelGroups.asStateFlow()

    private val _sxmSelectionSaveError = MutableStateFlow<String?>(null)
    val sxmSelectionSaveError: StateFlow<String?> = _sxmSelectionSaveError.asStateFlow()

    private var channelAccountCount = 0
    private var channelLoadErrors: List<String> = emptyList()
    private var rawProviderChannels: List<Channel> = emptyList()
    private var providerInventoryLoaded = false
    private var settingsReadyForMigration = false
    private val channelLoadGeneration = AtomicLong(0)
    private val sxmSelectionMutex = Mutex()
    private var sxmMigrationJob: Job? = null

    private val _lovedTracks = MutableStateFlow<List<LovedTrack>>(emptyList())
    val lovedTracks: StateFlow<List<LovedTrack>> = _lovedTracks.asStateFlow()

    private var favoriteIds = mutableListOf<String>()
    /** Still saved by `name|stream address`: until every account has loaded once (beads_adagio-bxtw). */
    private var favoritesByAddress = false
    /** A stored favourite's ID by each ID it had before it was matched again to a re-added account. */
    private var formerFavoriteIds = mapOf<String, String>()
    private val _favoriteKeys = MutableStateFlow<Set<String>>(emptySet())
    val favoriteKeys: StateFlow<Set<String>> = _favoriteKeys.asStateFlow()
    var sortPrefixes: List<String> = listOf("Radio: ", "TV: ")
        private set
    var sortMode: SortMode = SortMode.ACCOUNT_ORDER
        private set
    var groupSortMode: SortMode = SortMode.ACCOUNT_ORDER
        private set
    var groupingMode: ChannelGroupingMode = ChannelGroupingMode.ALL_GROUPS
        private set
    var espnPollingIntervalSeconds: Int = 15
    /**
     * SXM now-playing poll interval (beads_adagio-59p.3.2). Set from persisted
     * settings on load and by SettingsViewModel on change; consumed clamped
     * (10–45s) so stored garbage can't produce a runaway timer.
     */
    var sxmPollIntervalSeconds: Int = AppSettings.SXM_POLL_INTERVAL_DEFAULT

    // Group management
    private var enabledGroups: MutableSet<String>? = null  // null = all enabled
    private val _enabledGroupNames = MutableStateFlow<Set<String>?>(null)
    val enabledGroupNames: StateFlow<Set<String>?> = _enabledGroupNames.asStateFlow()
    private var favoriteGroupOrder = mutableListOf<String>()
    private val _allGroupNames = MutableStateFlow<Set<String>>(emptySet())
    val allGroupNames: StateFlow<Set<String>> = _allGroupNames.asStateFlow()
    // Saved favourite order (a List: a Set would not re-emit on a pure reorder).
    private val _favoriteGroupNames = MutableStateFlow<List<String>>(emptyList())
    val favoriteGroupNames: StateFlow<List<String>> = _favoriteGroupNames.asStateFlow()

    val espnGames: StateFlow<Map<String, ESPNGameInfo>> = espnScoreService.gamesByChannel

    /**
     * Deletes everything stored and in memory. Waits for the read at launch and for a change being stored, and
     * holds back later ones: each of them would bring the old accounts back.
     */
    suspend fun deleteAllData() = withContext(NonCancellable) {
        storedStateRead.await()
        customPlaylistManager.isLoaded.first { it }
        // fgnl (PO ruling): the load running now is cancelled, and a channel-ID migration it started finishes the
        // write it is in, and no other, before anything is deleted: none lands after the deletion.
        channelLoadGeneration.incrementAndGet()
        // No timeout: a write cut off could still land. Only said when it is slow.
        val slow = launch {
            delay(5_000)
            DebugLogger.log("Delete All is waiting for a channel ID update to finish", DebugLogger.Category.GENERAL)
        }
        channelIdMigrationMutex.withLock {
            slow.cancel()
            accountsMutex.withLock {
                savedListsMutex.withLock {
                    resetAll()
                    persistenceService.deleteAllData()
                }
            }
        }
    }

    private suspend fun resetAll() {
        // First: from here to the deletion nothing waits, so no playlist change gets in between.
        customPlaylistManager.resetAll()
        // A load still running must not publish the old channels after the reset.
        channelLoadGeneration.incrementAndGet()
        _isLoading.value = false
        _accountsRetrying.value = false
        onChannelsGone(null)
        _accounts.value = emptyList()
        _knownAccounts.value = emptyList()
        accountsUnreadable = null
        _accountsError.value = null
        _channels.value = emptyList()
        _groups.value = emptyList()
        _groupsWithCustom.value = emptyList()
        _carGroups.value = emptyList()
        _groupChannelCounts.value = emptyMap()
        _customGroupChannelCounts.value = emptyMap()
        _loadError.value = null
        _failedAccountErrors.value = emptyList()
        _allGroupNames.value = emptySet()
        _lovedTracks.value = emptyList()
        _trackMetadata.value = emptyMap()
        _feedMetadata.value = emptyMap()
        epgByAccount.clear()
        fullEpg = emptyMap()
        sharedEpgOwner = emptyMap()
        shortEpg.clear()
        shortEpgExpiry?.cancel()
        _epgEntries.value = emptyMap()
        // Not awaited (see above). Queued behind a rebuild already running, which would put the old guide back.
        scope.launch { publishEpg() }
        favoriteIds = mutableListOf()
        _renamedChannelIds.value = emptyMap()
        _favoriteKeys.value = emptySet()
        favoritesUnread = false
        favoritesByAddress = false
        formerFavoriteIds = emptyMap()
        lovedTracksUnread = false
        enabledGroups = null
        _enabledGroupNames.value = null
        favoriteGroupOrder = mutableListOf()
        _favoriteGroupNames.value = emptyList()
        sortPrefixes = listOf("Radio: ", "TV: ")
        // As iOS Delete All: a new install's sort (parity-74c).
        sortMode = SortMode.ACCOUNT_ORDER
        groupSortMode = SortMode.ACCOUNT_ORDER
        groupingMode = ChannelGroupingMode.ALL_GROUPS
        channelAccountCount = 0
        channelLoadErrors = emptyList()
        rawProviderChannels = emptyList()
        providerInventoryLoaded = true
        settingsReadyForMigration = true
        groupSettingsUnread = false
        _sxmChannelGroups.value = emptySet()
        _rawChannelGroupInventory.value = RawChannelGroupInventory.NoAccounts
        invalidateSxmRuntime(keepCurrentChannel = false)
        CoverProvider.forget()
    }

    private var hasSxmChannels = false

    private val _initialLoadComplete = CompletableDeferred<Unit>()

    /** Suspends until the initial channel load from init has completed. */
    suspend fun awaitInitialLoad() = _initialLoadComplete.await()

    /** Completed once the settings, accounts, favourites and loved songs were read at launch. */
    private val storedStateRead = CompletableDeferred<Unit>()
    private val accountsMutex = Mutex()
    /** Held by a channel-ID migration while it writes, and by Delete All, which waits for it. Taken before the others. */
    private val channelIdMigrationMutex = Mutex()
    private val savedListsMutex = Mutex()
    /** The stored favourites or saved songs were not read, so those in memory must not be saved over them. */
    private var favoritesUnread = true
    private var lovedTracksUnread = true
    /** The settings could not be read, so the group choices in memory are defaults. */
    private var groupSettingsUnread = false
    /**
     * Refresh tokens each account's present sign-in has had since launch. Audiobookshelf sessions started with
     * one of them may store their refreshed tokens; those from before another sign-in may not.
     */
    private val signInTokens = mutableMapOf<String, MutableSet<String?>>()
    /** Accounts are stored but could not be read, so the list in memory must not be saved over them. */
    @Volatile private var accountsUnreadable: AccountsUnreadableException? = null
        set(value) {
            field = value
            _unreadableAccountsError.value = value?.message
        }

    /** Whether accounts are stored that can't be read; waits for the read at launch. */
    suspend fun storedAccountsUnreadable(): Boolean = storedAccountsProblem() != null

    /** Why stored accounts can't be read, for the user, or null; waits for the read at launch. */
    suspend fun storedAccountsProblem(): String? {
        storedStateRead.await()
        return accountsUnreadable?.message
    }

    /**
     * parity-t68.67, after the user confirms: the saved accounts that can't be read are set aside, and the app starts
     * with none; favourites, saved songs, playlists, settings and downloads stay. A failure is shown through
     * [accountsError], with nothing changed.
     */
    suspend fun startOverWithAccountsOnly() {
        try {
            withContext(NonCancellable) { accountsMutex.withLock { persistenceService.startOverWithAccountsOnly() } }
        } catch (e: AccountStorageException) {
            _accountsError.value = e.message
            return
        }
        loadAllChannels()
    }

    /** For the app's return to the foreground (as on iOS). */
    suspend fun retryUnreadableAccounts() {
        if (storedAccountsUnreadable()) loadAllChannels()
    }

    /** Call with [accountsMutex] held. */
    private suspend fun readAccounts() {
        try {
            _accounts.value = persistenceService.loadAccounts()
            _knownAccounts.value = _accounts.value
            accountsUnreadable = null
            _accountsError.value = null
            giveOwnerlessDownloads()
        } catch (e: AccountsUnreadableException) {
            accountsUnreadable = e
            _knownAccounts.value = null
            _accountsError.value = e.message
        }
    }

    /**
     * beads_adagio-m4no: downloads from before per-account rows go to the only Audiobookshelf account, on or off;
     * with two or more nobody can tell whose they are, so they stay hidden. Call with [accountsMutex] held: no account
     * comes or goes meanwhile. A failure leaves them as they were and never stops reading or changing accounts.
     */
    private suspend fun giveOwnerlessDownloads() {
        // Null for none and for two or more.
        val abs = _accounts.value.singleOrNull { it.type is AccountType.Audiobookshelf } ?: return
        try {
            audiobookDownloads.giveOwnerlessTo(abs.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLogger.log("Earlier ABS downloads not given: ${e::class.simpleName}", DebugLogger.Category.DOWNLOAD)
        }
    }

    /**
     * The only way to change the accounts: one at a time, after the read at launch (which replaces the whole
     * list), and in memory only once stored. Throws [AccountStorageException], with nothing changed, while
     * the stored accounts can't be read or when saving fails. [onSaved] runs just before [accounts] re-emits,
     * [andThen] just after, both before the next change.
     */
    internal suspend fun changeAccounts(
        onSaved: () -> Unit = {},
        andThen: suspend () -> Unit = {},
        beforeSave: suspend () -> Unit = {},
        change: (List<Account>) -> List<Account>,
    ) {
        withContext(NonCancellable) {
            storedStateRead.await()
            accountsMutex.withLock {
                if (accountsUnreadable != null) readAccounts()
                accountsUnreadable?.let { throw it }
                val updated = change(_accounts.value)
                // Nothing to store, for example when the account to change is gone.
                if (updated != _accounts.value) {
                    beforeSave()
                    persistenceService.saveAccounts(updated)
                }
                onSaved()
                _accounts.value = updated
                _knownAccounts.value = updated
                _accountsError.value = null
                giveOwnerlessDownloads() // the first ABS account may just have come
                andThen()
            }
        }
    }

    /** [changeAccounts] for a change made in a list: a failure is shown there, through [accountsError]. */
    private suspend fun tryChangeAccounts(onSaved: () -> Unit = {}, change: (List<Account>) -> List<Account>): Boolean =
        try {
            changeAccounts(onSaved, change = change)
            true
        } catch (e: AccountStorageException) {
            _accountsError.value = e.message
            false
        }

    init {
        // A matching table landing (possibly minutes after launch thanks to the
        // retry loop, beads_adagio-59p.3.4) drives SXM state: feed polling
        // starts, and the already-playing channel gets its metadata attached
        // late by re-running the polling entry point. Restarting an
        // already-mapped poll is harmless (one extra immediate fetch).
        sxmMetadataService.onMappingBuilt = {
            hasSxmChannels = sxmMetadataService.hasMappedChannels()
            startFeedPollingIfNeeded()
            currentMetadataChannel?.let { startTrackMetadataPolling(it) }
        }
        scope.launch {
            val settingsResult = persistenceService.loadSettingsResult()
            // Not read, so an existing install: it keeps the A-Z it had (parity-74c).
            val settings = settingsResult.settings
                ?: AppSettings(sxmChannelGroups = null, sortMode = SortMode.ALPHABETICAL, groupSortMode = SortMode.ALPHABETICAL)
            groupSettingsUnread = settingsResult is SettingsLoadResult.Failure
            settingsReadyForMigration = settingsResult !is SettingsLoadResult.Failure
            if (!settingsReadyForMigration) {
                _sxmSelectionSaveError.value = "Settings could not be loaded. SiriusXM group migration is paused."
            }
            sortPrefixes = settings.sortPrefixes
            sortMode = settings.sortMode
            groupSortMode = settings.groupSortMode
            groupingMode = settings.channelGroupingMode
            espnPollingIntervalSeconds = settings.espnPollingIntervalSeconds
            sxmPollIntervalSeconds = settings.sxmPollIntervalSeconds
            _sxmChannelGroups.value = settings.sxmChannelGroups
            useGroupSettings(settings)
            accountsMutex.withLock { readAccounts() }
            savedListsMutex.withLock { readSavedLists() }
            storedStateRead.complete(Unit)
            rebuildGroups() // custom groups show during the first load, with their favourites marked
            loadAllChannels()
            _initialLoadComplete.complete(Unit)
        }
        scope.launch {
            combine(
                customPlaylistManager.playlists,
                customPlaylistManager.isLoaded,
                customPlaylistManager.loadError,
            ) { _, _, _ -> Unit }.collect {
                rebuildGroups()
                refreshRawInventoryAndSxm()
            }
        }
        scope.launch {
            storedStateRead.await()
            customPlaylistManager.playlists.collect(::renameLovedLoginNames)
        }
    }

    private fun startFeedPollingIfNeeded() {
        if (!hasSxmChannels) {
            feedJob?.cancel()
            feedJob = null
            return
        }
        if (feedJob != null) return // already polling
        val generation = sxmRuntimeGeneration
        dropStaleFeedRows()
        feedJob = scope.launch {
            while (true) {
                val feed = sxmMetadataService.getFeed().getOrNull()
                // Currency check first: a superseded fetch drops nothing.
                if (generation != sxmRuntimeGeneration) return@launch
                if (feed == null) dropStaleFeedRows() else publishFeed(feed)
                delay(30_000L)
            }
        }
    }

    /**
     * Publish even an empty feed: ad cuts drop rows, and talk channels hold
     * theirs, aged by the feed's own last sighting (beads_adagio-ir7.5/.6).
     */
    private fun publishFeed(feed: Map<String, TrackMetadata>) {
        val now = clock()
        val merged = SxmAdHold.mergeFeed(
            _feedMetadata.value, feed, feedLastRealSeen, sxmMetadataService::isNonMusicChannel, now,
        )
        feed.keys.forEach {
            lastRealSeen[it] = now
            feedLastRealSeen[it] = now
        }
        if (merged != _feedMetadata.value) {
            _feedMetadata.value = merged
            DebugLogger.log("Feed loaded: ${merged.size} channels with track data", DebugLogger.Category.SXM)
        }
    }

    /** beads_adagio-ir7.7: on feed (re)start and on every failed feed fetch. */
    private fun dropStaleFeedRows() {
        val fresh = SxmAdHold.dropStaleFeedRows(_feedMetadata.value, feedLastRealSeen, clock())
        if (fresh != _feedMetadata.value) _feedMetadata.value = fresh
    }

    /** [channelCount] is the added account's own; [newGroupsHidden] says whether its new groups start hidden (iOS "Account Ready"). */
    data class AddAccountResult(
        val channelCount: Int,
        val newGroupCount: Int,
        val accountName: String = "",
        val newGroupsHidden: Boolean = false,
    )

    /**
     * Pre-save check for M3U/Xtream accounts (parity-t68.30); other types are validated by their
     * connection test. Throws [AccountValidationException] and never touches the saved accounts.
     */
    suspend fun validateAccount(account: Account) {
        when (val type = account.type) {
            is AccountType.M3U -> validateChannelAccount(account.name) { m3uParser.parse(type.url) }
            is AccountType.XtreamCodes -> validateChannelAccount(account.name) { xtreamApi.getChannels(type, preSaveCheck = true) }
            else -> Unit
        }
    }

    /** Throws [AccountStorageException], with nothing changed, when the account can't be stored. */
    suspend fun addAccount(account: Account, enableAllGroups: Boolean = false): AddAccountResult {
        val existingGroups = _allGroupNames.value.toSet()
        changeAccounts { it + account }
        loadAllChannels()

        // A custom playlist group's name is not new (as on iOS): the account's channels join that group.
        val customNames = customChannels().mapTo(mutableSetOf()) { it.group }
        val customGroups = (_allGroupNames.value - existingGroups).intersect(customNames)
        // Only this account's: another one that just came back is not new.
        val ownGroups = _channels.value.filter { it.accountId == account.id }.mapTo(mutableSetOf()) { it.group }
        val newGroups = ownGroups - existingGroups - customNames - enabledGroups.orEmpty() - favoriteGroupOrder.toSet()
        // When enableAllGroups is true (first-time setup), ensure all groups are enabled
        if (enableAllGroups) {
            enabledGroups = null
            _enabledGroupNames.value = null
            saveGroupSettings()
            rebuildGroups()
        } else if (existingGroups.isNotEmpty() && (newGroups.isNotEmpty() || enabledGroups != null)) {
            // Anything not in enabledGroups is hidden, so new groups only have to be left out.
            enabledGroups = ((enabledGroups ?: everyGroupExcept(newGroups, existingGroups)) + customGroups).toMutableSet()
            _enabledGroupNames.value = enabledGroups?.toSet()
            saveGroupSettings()
            rebuildGroups()
        }

        return AddAccountResult(
            channelCount = _channels.value.count { it.accountId == account.id },
            newGroupCount = newGroups.size,
            accountName = account.name,
            // False at setup, or when no account's groups came before (custom playlists only): nothing was hidden.
            newGroupsHidden = newGroups.any { !isGroupEnabled(it) },
        )
    }

    // -------------------------------------------------------------------------
    // Account-edit listeners (beads_adagio-59p.1.4)
    // -------------------------------------------------------------------------

    /**
     * Invoked synchronously with the account id on every [updateAccount] /
     * [deleteAccount] — NOT on [updateAccountTokens], which is the
     * token-rotation persistence path. Lets AudiobookshelfApiProvider evict
     * its cached API when an account is edited (fresh login mints new tokens)
     * or deleted, while rotation re-emits keep the same live instance.
     */
    private val accountEditListeners = CopyOnWriteArrayList<(String) -> Unit>()

    /** Registers [listener] for account edit/delete events. Never unregistered — callers are singletons. */
    fun addAccountEditListener(listener: (String) -> Unit) {
        accountEditListeners += listener
    }

    private fun notifyAccountEdited(accountId: String) {
        accountEditListeners.forEach { it(accountId) }
    }

    /** Throws [AccountStorageException], with nothing changed, when the change can't be stored. */
    suspend fun updateAccount(account: Account) {
        // Evict caches BEFORE the accounts flow re-emits so collectors never
        // resolve against a stale API instance (beads_adagio-59p.1.4 B1).
        var before: Account? = null
        val logos = _channels.value.filter { it.accountId == account.id }.mapNotNullTo(mutableSetOf()) { it.logoURL }
        changeAccounts(
            onSaved = { noteSignIn(account); notifyAccountEdited(account.id) },
            // Its queued book places follow it, with the edit and before the next one (beads_adagio-ousq, -h0fp).
            andThen = { before?.let { withContext(Dispatchers.IO) { bookPlaces.get().accountEdited(it, account) } } },
            beforeSave = { before?.let { keepDownloadPlaces(it, account) } },
        ) { accounts ->
            before = accounts.find { it.id == account.id }
            accounts.map { if (it.id == account.id) account else it }
        }
        try {
            loadAllChannels()
        } finally {
            // Its old addresses can hold the old login (beads_adagio-ycic). After the reload, which gives the new ones.
            before?.takeIf { it.type != account.type }?.let { forgetCovers(it, logos) }
        }
    }

    /**
     * [before] is about to be saved as [after]: when that is another user, its downloads' places with no user stay
     * [before]'s user's (beads_adagio-y99u). Before the save, so a failed or cut-short edit leaves them correctly kept;
     * a failure here saves nothing. An address-only edit by the same user changes nothing.
     */
    private suspend fun keepDownloadPlaces(before: Account, after: Account) {
        if (before.type !is AccountType.Audiobookshelf) return
        val user = bookPlaces.get().userOf(before)
        if (user == bookPlaces.get().userOf(after)) return
        try {
            withContext(Dispatchers.IO) { audiobookDownloads.keepPlacesWith(before.id, user) }
        } catch (_: Exception) {
            DebugLogger.log("Edited account not saved: its downloads' places could not be kept", DebugLogger.Category.DOWNLOAD)
            throw AccountStorageException("Your accounts could not be saved on this device, so nothing was changed. Try again.")
        }
    }

    /** An edit with another token is another sign-in. */
    private fun noteSignIn(account: Account) {
        val token = (account.type as? AccountType.Audiobookshelf)?.refreshToken
        if (signInTokens[account.id]?.contains(token) != true) signInTokens[account.id] = mutableSetOf(token)
    }

    /**
     * Stores the [tokens] that a session started with [signIn] got from the server (beads_adagio-59p.1.5). Only
     * the tokens change, on the account as it is by then, and only while it has that server and sign-in. No
     * channel reload. A refused refresh stores nothing: another session may have stored a newer pair. Runs in
     * the background, so a failure is only logged; the old tokens stay stored.
     */
    suspend fun updateAccountTokens(
        accountId: String,
        signIn: AccountType.Audiobookshelf,
        tokens: AudiobookshelfAuth.Tokens,
    ) {
        try {
            changeAccounts { accounts ->
                accounts.map { account ->
                    val type = account.type as? AccountType.Audiobookshelf
                    if (account.id != accountId || type == null) return@map account
                    val own = signInTokens.getOrPut(accountId) { mutableSetOf(type.refreshToken) }
                    if (type.host != signIn.host || type.username != signIn.username || signIn.refreshToken !in own) {
                        return@map account
                    }
                    own += tokens.refreshToken
                    account.copy(type = type.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken))
                }
            }
        } catch (_: AccountStorageException) {
            DebugLogger.log("Refreshed sign-in could not be saved", DebugLogger.Category.GENERAL)
        }
    }

    /** A change that can't be stored is not made; see [accountsError]. */
    suspend fun toggleAccountEnabled(accountId: String) {
        val saved = tryChangeAccounts { accounts ->
            accounts.map { if (it.id == accountId) it.copy(isEnabled = !it.isEnabled) else it }
        }
        if (saved) loadAllChannels()
    }

    /** An account whose removal can't be stored stays; see [accountsError]. */
    suspend fun deleteAccount(accountId: String) {
        keepFavoritesFromAccountsHere(accountId)
        var deleted: Account? = null
        val saved = tryChangeAccounts(onSaved = { notifyAccountEdited(accountId) }) { accounts ->
            deleted = accounts.find { it.id == accountId }
            accounts.filter { it.id != accountId }
        }
        if (!saved) return
        deleted?.let { dropFavoriteGroupsOf(it) }
        val logos = _channels.value.filter { it.accountId == accountId }.mapNotNullTo(mutableSetOf()) { it.logoURL }
        onChannelsGone(accountId)
        try {
            audiobookDownloads.deleteAllForAccount(accountId) // beads_adagio-295
            loadAllChannels()
        } finally {
            // Last: until the reload the car can still list the old channels, which gives their logos an address.
            deleted?.let { forgetCovers(it, logos) }
        }
    }

    /** parity-9f5: starred By Source groups ("<account> \u2014 <group>") of a [deleted] account go with it. */
    private suspend fun dropFavoriteGroupsOf(deleted: Account) {
        if (_accounts.value.any { it.name == deleted.name }) return // another account of that name keeps them
        storedStateRead.await()
        val prefix = deleted.name + SOURCE_SEPARATOR
        if (favoriteGroupOrder.none { it.startsWith(prefix) }) return
        favoriteGroupOrder.removeAll { it.startsWith(prefix) }
        _favoriteGroupNames.value = favoriteGroupOrder.toList()
        saveGroupSettings()
    }

    /**
     * B1: the favourites of the account [accountId], about to be deleted, never go to an account that is here now
     * when they are matched again: only to one added later, such as the same account added again (parity-1wr).
     * Before the deletion: what is marked and then kept is harmless, unlike a deletion not marked.
     */
    private suspend fun keepFavoritesFromAccountsHere(accountId: String) {
        fun isOwn(entry: String) = favoriteId(entry).substringBefore(':') == accountId && entryFinder(entry) != null
        if (favoriteIds.none(::isOwn)) return
        changeSaved("favorites", ::favoritesUnread) {
            val here = _accounts.value.map { it.id }.filter { it != accountId }
            val updated = favoriteIds.map { if (isOwn(it)) notFor(it, here) else it }
            if (updated != favoriteIds) {
                persistenceService.saveFavoriteIds(updated)
                setFavorites(updated)
            }
        }
    }

    /**
     * Ends the cover addresses of a [deleted] account, or of one as it was before an edit: its channels' [logos] and
     * all else on its server. The
     * logos of the channels that remain stay, so that what is playing or listed in the car keeps its cover.
     */
    private fun forgetCovers(deleted: Account, logos: Set<String>) {
        val server = when (val type = deleted.type) {
            is AccountType.M3U -> type.url.toHttpUrlOrNull()?.resolve("/")
            is AccountType.XtreamCodes -> type.host.toHttpUrlOrNull()
            is AccountType.Subsonic -> type.host.toHttpUrlOrNull()
            is AccountType.Audiobookshelf -> type.host.toHttpUrlOrNull()
        }?.let { it.toString().trimEnd('/') + "/" } // with its path: another server can be beside it on that host
        fun isOnServer(url: String) = server != null && url.toHttpUrlOrNull()?.toString()?.startsWith(server) == true
        val remaining = (_channels.value + customChannels()).mapNotNullTo(mutableSetOf()) { it.logoURL }
        CoverProvider.forget { it !in remaining && (it in logos || isOnServer(it)) }
    }

    /**
     * Reloads every account's channels and guide. Not cancellable by the caller: a load half done when a
     * screen closes would leave Live without a deleted, toggled or added account's change (a load that
     * this one superseded never publishes), so it runs to the end and publishes once. When a newer load
     * replaces this one, returns after that one: callers such as [addAccount] read the result.
     */
    suspend fun loadAllChannels() {
        withContext(NonCancellable) {
            accountsMutex.withLock {
                if (accountsUnreadable != null) readAccounts() else _accountsError.value = null
            }
            savedListsMutex.withLock { readSavedLists() }
            loadChannelsAndGuide()
            _isLoading.first { !it }
        }
    }

    /** One try at [account]'s channels, with their IDs and names as listed. Only cancellation is thrown. */
    private suspend fun loadAccountChannels(account: Account): Result<List<Channel>> = try {
        val channels = when (account.type) {
            is AccountType.M3U -> m3uParser.parse(account.type.url)
            is AccountType.XtreamCodes -> xtreamApi.getChannels(account.type)
            else -> emptyList()
        }
        val strip = (account.type as? AccountType.XtreamCodes)?.stripStreamIDs == true
        Result.success(
            channels.map {
                it.copy(
                    id = "${account.id}:${it.id}",
                    accountName = account.name,
                    accountId = account.id,
                    name = if (strip) stripNumberPrefix(it.name) else it.name,
                )
            },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun loadChannelsAndGuide() {
        val generation = channelLoadGeneration.incrementAndGet()
        _isLoading.value = true
        _error.value = null
        _rawChannelGroupInventory.value = RawChannelGroupInventory.Loading
        providerInventoryLoaded = false
        sxmMigrationJob?.cancel()
        invalidateSxmRuntime(keepCurrentChannel = true)
        sxmMetadataService.matchChannels(emptyList(), _sxmChannelGroups.value.orEmpty(), sortPrefixes)

        try {
            val channelAccounts = _accounts.value.filter {
                it.type is AccountType.M3U || it.type is AccountType.XtreamCodes
            }
            // parity-0l4, as iOS loadChannels(of: enabled): an account that is off is not fetched. For the favourites
            // it is as one that failed ([convertFavorites]): what may be its channel waits until it is on.
            val (enabledAccounts, offAccounts) = channelAccounts.partition { it.isEnabled }
            val results = MutableList<Result<List<Channel>>?>(enabledAccounts.size) { null }

            /**
             * Publishes the channels of [results] in account order, a failed account's as missing. Not [final]: before the
             * retry, so the errors, the inventory and the guide wait for it. False when this load was replaced.
             */
            suspend fun publish(final: Boolean): Boolean {
                val visibleChannels = mutableListOf<Channel>()
                val loadErrors = mutableListOf<String>()
                val failed = mutableListOf<Account>()
                var enabledError = accountsUnreadable?.message?.also { loadErrors += it }
                val failedErrors = mutableListOf<String>()
                for ((i, account) in enabledAccounts.withIndex()) {
                    results[i]!!.onSuccess { visibleChannels.addAll(it) }.onFailure { e ->
                        val reason = channelLoadErrorMessage(e)
                        val message = "Failed to load ${account.name}: $reason"
                        loadErrors.add(message)
                        failed += account
                        failedErrors += "${account.name}: $reason"
                        if (enabledError == null) enabledError = message
                    }
                }
                if (generation != channelLoadGeneration.get()) return false
                // Only surface errors if no channels loaded at all, and never a disabled account's
                if (final && visibleChannels.isEmpty() && enabledError != null) _error.value = enabledError

                // Before the channels are published: the startup stream is looked up once they are.
                if (accountsUnreadable == null) migrateChannelIds(generation, visibleChannels)
                // Cancelled meanwhile, by Delete All too: publishes and saves nothing.
                if (generation != channelLoadGeneration.get()) return false

                val withFavorites = visibleChannels.map { channel ->
                    channel.copy(isFavorite = favoriteKey(channel) in _favoriteKeys.value)
                }

                _channels.value = withFavorites
                if (final) _accountsRetrying.value = false
                rawProviderChannels = visibleChannels
                // cahj item 3: also when an account keeps failing; what it may have waits for it.
                if (accountsUnreadable == null) convertFavorites(generation, visibleChannels, failed + offAccounts)
                val groupsReturned = showGroupsOfReturnedAccounts()
                rebuildGroups()
                if (final) {
                    channelAccountCount = channelAccounts.size
                    channelLoadErrors = loadErrors.toList()
                    _loadError.value = enabledError
                    _failedAccountErrors.value = failedErrors
                    providerInventoryLoaded = true
                }
                refreshRawInventoryAndSxm(generation)
                if (groupsReturned) saveGroupSettings()
                if (!final) return generation == channelLoadGeneration.get()
                loadEPG(generation)
                if (generation != channelLoadGeneration.get()) return false
                espnScoreService.epgDataProvider = { _epgEntries.value }
                espnScoreService.matchChannels(withFavorites, sortPrefixes)
                if (espnPollingIntervalSeconds > 0) {
                    espnScoreService.setPollingEnabled(true)
                }
                return true
            }

            for ((i, account) in enabledAccounts.withIndex()) {
                if (generation != channelLoadGeneration.get()) return // replaced by a newer load
                results[i] = loadAccountChannels(account)
            }
            // parity-409, as iOS loadChannelsWithRetry: an account that failed is tried once more after a pause.
            // One pause for all of them, so a car cold start with several down waits it once.
            val retry = enabledAccounts.indices.filter { results[it]!!.isFailure }
            if (retry.isNotEmpty()) {
                // beads_adagio-6xcy: the others' channels are shown now; the retried ones join them in their place.
                if (results.any { it!!.getOrNull()?.isNotEmpty() == true }) {
                    _accountsRetrying.value = true
                    if (!publish(final = false)) return
                }
                DebugLogger.log("Channel load: retrying ${retry.size} account(s)", DebugLogger.Category.GENERAL)
                delay(channelRetryDelayMs)
                for (i in retry) {
                    if (generation != channelLoadGeneration.get()) return // replaced, or Delete All: no retry
                    results[i] = loadAccountChannels(enabledAccounts[i])
                }
            }
            publish(final = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation != channelLoadGeneration.get()) return
            _error.value = UrlSanitizer.redact(e.message ?: "Unknown error")
            channelLoadErrors = listOf(_error.value ?: "Channel inventory failed")
            providerInventoryLoaded = true
            refreshRawInventoryAndSxm(generation)
        } finally {
            if (generation == channelLoadGeneration.get()) {
                _isLoading.value = false
                _accountsRetrying.value = false
            }
        }
    }

    /**
     * beads_adagio-fgnl: stored keys of [loaded] channels (of accounts that are on and loaded some) move from their
     * legacy ID to the new one: favourites, startup stream, car resume station, last played and playlist entries.
     * Each store on its own, written only when read and changed: one that fails is done at the next load. Only counts
     * are logged.
     */
    private suspend fun migrateChannelIds(generation: Long, loaded: List<Channel>) = channelIdMigrationMutex.withLock {
        val ids = ChannelIdMigration.mapping(loaded)
        if (ids.isEmpty()) return@withLock
        var renamedCount = 0
        var failedCount = 0
        suspend fun store(rename: suspend () -> Int) {
            // A newer load, or Delete All, cancelled this one: no write starts.
            if (generation != channelLoadGeneration.get()) return
            try {
                renamedCount += rename()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failedCount++
            }
        }
        if (generation != channelLoadGeneration.get()) return@withLock
        _renamedChannelIds.value = ids
        store { // favourites
            savedListsMutex.withLock {
                if (generation != channelLoadGeneration.get() || favoritesUnread || favoritesByAddress) return@withLock 0
                val updated = ChannelIdMigration.favorites(favoriteIds, ids)
                if (updated == favoriteIds) return@withLock 0
                persistenceService.saveFavoriteIds(updated)
                favoriteIds.count { favoriteId(it) in ids }.also { setFavorites(updated) }
            }
        }
        store { if (persistenceService.renameChannelIdsInSettings(ids)) 1 else 0 }
        store { if (persistenceService.renameLastPlayedChannel(ids)) 1 else 0 }
        store { customPlaylistManager.renameSourceChannelIds(ids) }
        if (renamedCount > 0) DebugLogger.log("channel IDs updated: $renamedCount", DebugLogger.Category.GENERAL)
        if (failedCount > 0) DebugLogger.log("channel IDs not updated in $failedCount stores", DebugLogger.Category.GENERAL)
    }

    /** Reads the favourites and saved songs that were not read yet. Call with [savedListsMutex] held. */
    private suspend fun readSavedLists() {
        if (favoritesUnread) {
            runCatching { persistenceService.favoritesNeedConversion() to persistenceService.loadFavoriteIds() }
                .onSuccess { (byAddress, ids) ->
                    favoritesUnread = false
                    favoritesByAddress = byAddress
                    setFavorites(ids)
                }
        }
        if (lovedTracksUnread) {
            runCatching { persistenceService.loadLovedTracks() }.onSuccess {
                lovedTracksUnread = false
                _lovedTracks.value = it
            }
        }
    }

    /**
     * Changes the favourites or the saved songs: one change at a time, after the read at launch, which replaces
     * both. [change] stores first and then sets the memory, so a failed save changes nothing; it is only
     * reported, without the cause, which can quote an address. While the stored ones are [unread], the change is
     * refused and they are read again: made on an empty list, it could remove what it was meant to add.
     */
    private suspend fun changeSaved(
        what: String,
        unread: () -> Boolean,
        change: suspend () -> Unit,
    ) = withContext(NonCancellable) {
        storedStateRead.await()
        savedListsMutex.withLock {
            try {
                val refused = unread()
                readSavedLists()
                check(!refused)
                change()
            } catch (_: Exception) {
                DebugLogger.log("Could not save $what", DebugLogger.Category.GENERAL)
                // Still unread: this can last, so say what gets out of it, as for accounts.
                _error.value = if (unread()) unreadableMessage(what, forGood = false) else "Could not save your $what."
            }
        }
    }

    /**
     * beads_adagio-bxtw: favourites saved by `name|stream address` are stored by channel ID instead, and old ones
     * not matched yet ([matchOldFavorites]) are matched again, once every account's channels ([providerChannels],
     * those that are on; parity-0l4) and the playlists have loaded. An account that [failed] to load, or is off, doesn't
     * hold that up (beads_adagio-cahj): only what could be its channel waits for it. An old one never goes: not matched, it
     * stays hidden (9f2j by design). When the favourites changed, the playlists are renamed again (c5nz). A failure is
     * only logged: tried at the next load.
     */
    private suspend fun convertFavorites(generation: Long, providerChannels: List<Channel>, failed: List<Account>) = savedListsMutex.withLock {
        if (generation != channelLoadGeneration.get() || favoritesUnread || accountsUnreadable != null) return@withLock
        if (!customPlaylistManager.isLoaded.value || customPlaylistManager.loadError.value != null) return@withLock
        // A copy of a channel is that channel's favourite, as before beads_adagio-bxtw (see favoriteKey).
        val byId = providerChannels.associateBy { it.id }
        // kk7y: the old app keyed a copy by its own name and address (entry.asChannel), which its channel's can differ from.
        val copyKeys = HashMap<String, MutableSet<String>>()
        val channels = providerChannels + customChannels().map { copy ->
            sourceKey(copy)?.let { id -> byId[id]?.also { copyKeys.getOrPut(id) { HashSet() } += oldKeys(copy) } ?: copy.copy(id = id) } ?: copy
        }
        val unsure = mayBeOf(failed)
        var idsChanged = false
        try {
            if (favoritesByAddress) {
                val ids = withContext(Dispatchers.Default) {
                    matchOldFavorites(favoriteIds.indices.map { "$OLD_FAVORITE$it" }, favoriteIds, channels, channelFinders(), copyKeys, unsure)
                }
                val stored = persistenceService.convertFavorites(ids)
                favoritesByAddress = false
                setFavorites(stored)
                idsChanged = true
            } else {
                var ids: List<String> = favoriteIds
                if (ids.any { oldFavoriteIndex(it) != null }) {
                    val old = persistenceService.loadOldFavorites()
                    ids = withContext(Dispatchers.Default) { matchOldFavorites(ids, old, channels, channelFinders(), copyKeys, unsure) }
                }
                ids = rematchFavorites(ids, _accounts.value.mapTo(HashSet()) { it.id }, providerChannels, channelFinders(), unsure)
                if (ids != favoriteIds) {
                    persistenceService.saveFavoriteIds(ids)
                    setFavorites(ids)
                    idsChanged = true
                }
            }
            // c5nz: entries kept for old favourites matched now get their new names, not at the next launch.
            if (idsChanged) customPlaylistManager.renameLoginNames()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            DebugLogger.log("Could not convert favorites", DebugLogger.Category.GENERAL)
        }
    }

    /**
     * Whether a channel could be one of the [failed] accounts' too, which can't be seen: on the same server with the
     * same login in its Xtream address, or on a playlist's server. ponytail: a playlist with streams on other
     * servers is not seen; a guess between it and another account is then possible.
     */
    private fun mayBeOf(failed: List<Account>): (Channel) -> Boolean {
        fun authority(url: String) = url.toHttpUrlOrNull()?.let { "${it.host}:${it.port}" }
        val signs = failed.mapNotNull { account ->
            when (val type = account.type) {
                is AccountType.XtreamCodes -> authority(type.host)?.let { it to "/${type.username}/${type.password}/" }
                is AccountType.M3U -> authority(type.url)?.let { it to null }
                else -> null
            }
        }
        if (signs.isEmpty()) return { false }
        return { channel ->
            val here = authority(channel.streamURL)
            val addresses by lazy {
                listOfNotNull(channel.streamURL, runCatching { java.net.URLDecoder.decode(channel.streamURL.replace("+", "%2B"), "UTF-8") }.getOrNull())
            }
            signs.any { (server, login) -> server == here && (login == null || addresses.any { login in it }) }
        }
    }

    private fun setFavorites(ids: List<String>) {
        favoriteIds = ids.toMutableList()
        val keys = ids.mapTo(HashSet(), ::storedKey)
        formerFavoriteIds = if (favoritesByAddress) emptyMap() else ids.flatMap { e -> formerIds(e).map { it to favoriteId(e) } }.toMap()
        _favoriteKeys.value = keys
        _channels.value = _channels.value.map { channel ->
            val isFavorite = favoriteKey(channel) in keys
            if (channel.isFavorite == isFavorite) channel else channel.copy(isFavorite = isFavorite)
        }
        rebuildGroups()
    }

    suspend fun toggleFavorite(channel: Channel) {
        // parity-ex5: as iOS toggleFavorite, a channel that isn't shown keeps its star; hiding only hides.
        if (channel.accountId != null && !isGroupEnabled(channel.group)) return
        toggleShownFavorite(channel)
    }

    private suspend fun toggleShownFavorite(channel: Channel) = changeSaved("favorites", ::favoritesUnread) {
        val key = favoriteKey(channel)
        val updated = when {
            favoriteIds.any { storedKey(it) == key } -> withoutFavorite(channel, key)
            favoritesByAddress -> favoriteIds + key
            else -> favoriteIds + favoriteEntry(key, keyChannel(channel, key)?.let(::channelFinder))
        }
        persistenceService.saveFavoriteIds(updated)
        setFavorites(updated)
    }

    /** [channel], or the channel it is a copy of, for its [favoriteKey] [key]. */
    private fun keyChannel(channel: Channel, key: String) = if (channel.id == key) channel else
        rawProviderChannels.find { it.id == key }
            // parity-0l4: its account is off, so not loaded; the copy, with that channel's name and address, stands in.
            // ponytail: a copy renamed by the user gives a finder with its own name; matched again only by that name.
            ?: key.substringBefore(':').takeIf { id -> _accounts.value.any { it.id == id } }
                ?.let { channel.copy(id = key, accountId = it) }

    /**
     * The favourites without [channel]'s ([key]), and without what would bring it back: an entry of an account that
     * is gone, which would be matched again to that channel, and an old one not matched yet that is its
     * `name|stream address`, or its address alone (ubwe). Call within [changeSaved].
     */
    private suspend fun withoutFavorite(channel: Channel, key: String): List<String> {
        if (favoritesByAddress) return favoriteIds.filter { it != key && it !in oldKeys(channel) }
        val target = keyChannel(channel, key)
        val finder = target?.let(::channelFinder)
        val accountIds = _accounts.value.mapTo(HashSet()) { it.id }
        val itsOldKeys = listOfNotNull(channel, target).flatMap(::oldKeys).mapTo(HashSet(), ::oldFavoriteHash)
        val itsAddresses = listOfNotNull(channel, target).flatMap(::oldAddresses).mapTo(HashSet(), ::sha256)
        val old = if (favoriteIds.any { oldFavoriteIndex(it) != null }) persistenceService.loadOldFavorites() else emptyList()
        return favoriteIds.filterNot { entry ->
            val id = favoriteId(entry)
            id == key ||
                (finder != null && id.substringBefore(':') !in accountIds && entryFinder(entry) == finder &&
                    target.accountId !in accountsBefore(entry)) ||
                oldFavoriteIndex(entry)?.let(old::getOrNull)?.ifEmpty { null }
                    ?.let { oldFavoriteHash(it) in itsOldKeys || oldFavoriteAddressHash(it) in itsAddresses } == true
        }
    }

    /**
     * Moves a favourite within those [shown] ([favoriteKey]s), in their saved order, which a drag has changed
     * already: favourites not shown, such as those of accounts that are off, keep their place.
     */
    suspend fun reorderFavorites(shown: Collection<String>, fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        changeSaved("favorites", ::favoritesUnread) {
            val keys = shown.toSet()
            val visible = favoriteIds.filter { storedKey(it) in keys }
            if (fromIndex !in visible.indices || toIndex !in visible.indices) return@changeSaved
            val updated = moveWithin(favoriteIds, visible, fromIndex, toIndex).toMutableList()
            persistenceService.saveFavoriteIds(updated)
            favoriteIds = updated
        }
    }

    /**
     * What Favorites lists, on the phone and in the car (iOS `favoriteChannels`): in saved order, a playlist copy for
     * a favourite not shown, and none of a hidden group (parity-ex5), which stays saved.
     */
    val favorites: Flow<List<Channel>> =
        combine(_channels, customPlaylistManager.playlists, _favoriteKeys, _enabledGroupNames) { channels, playlists, _, _ ->
            favoriteChannels(channels, playlists)
        }

    /** [favorites] now. */
    fun favoriteChannels(): List<Channel> = favoriteChannels(_channels.value, customPlaylistManager.playlists.value)

    private fun favoriteChannels(channels: List<Channel>, playlists: List<CustomPlaylist>): List<Channel> {
        val keys = _favoriteKeys.value
        val accountFavs = channels.filter { it.isFavorite && isGroupEnabled(it.group) }
        val customFavs = playlists.flatMap { playlist ->
            playlist.groups.flatMap { group -> group.entries.map { it.asChannel(group.name).copy(isFavorite = true) } }
        }.filter { favoriteKey(it) in keys }
        // Account channels first, so they win over their copies.
        return (accountFavs + customFavs).distinctBy(::favoriteKey).sortedBy(::favoriteIndexOf)
    }

    fun favoriteIndexOf(channel: Channel): Int {
        val key = favoriteKey(channel)
        return favoriteIds.indexOfFirst { storedKey(it) == key }
    }

    suspend fun clearAllFavorites() = changeSaved("favorites", ::favoritesUnread) {
        persistenceService.clearAllFavorites()
        favoritesByAddress = false
        setFavorites(emptyList())
    }

    fun updateSortPrefixes(prefixes: List<String>) {
        sortPrefixes = prefixes
        rebuildGroups()
        rematchSxmChannels()
    }

    fun updateSortMode(mode: SortMode) {
        sortMode = mode
        rebuildGroups()
    }

    fun updateGroupSortMode(mode: SortMode) {
        groupSortMode = mode
        rebuildGroups()
    }

    fun updateGroupingMode(mode: ChannelGroupingMode) {
        groupingMode = mode
        rebuildGroups()
    }

    fun isGroupEnabled(groupName: String): Boolean {
        return enabledGroups?.contains(groupName) ?: true
    }

    fun isGroupFavorite(groupName: String): Boolean {
        return groupName in favoriteGroupOrder
    }

    // Group changes wait for the read at launch, which replaces the choices in memory (parity-t68.69).

    suspend fun toggleGroupEnabled(groupName: String) {
        val hide = isGroupEnabled(groupName) // as shown when tapped: the read can't turn it around
        storedStateRead.await()
        if (hide && enabledGroups == null) {
            if (refuseWhileAccountsUnreadable()) return
            // First toggle: enable all groups except this one
            enabledGroups = everyGroupExcept(setOf(groupName)).toMutableSet()
        } else if (hide) {
            enabledGroups!!.remove(groupName)
            if (enabledGroups!!.any { it.startsWith(ALL_SHOWN_MARKER) }) enabledGroups!!.add(HIDDEN_MARKER + groupName)
        } else if (enabledGroups != null) {
            enabledGroups!!.add(groupName)
            enabledGroups!!.remove(HIDDEN_MARKER + groupName)
        }
        _enabledGroupNames.value = enabledGroups?.toSet()
        saveGroupSettings()
        rebuildGroups()
    }

    /**
     * For a change that would hide every group not known now: those of accounts that can't be read are not even
     * known by account, so nothing could bring them back (beads_adagio-c0g).
     */
    private fun refuseWhileAccountsUnreadable(): Boolean {
        _error.value = (accountsUnreadable ?: return false).message
        return true
    }

    /** "All groups shown" without [hidden], as a list for [enabledGroups]. */
    private fun everyGroupExcept(hidden: Set<String>, alsoKnown: Set<String> = emptySet()): Set<String> {
        val groups = _allGroupNames.value + favoriteGroupOrder + alsoKnown - hidden
        val missing = missingChannelAccounts().map { ALL_SHOWN_MARKER + it }
        return if (missing.isEmpty()) groups else groups + missing + hidden.map { HIDDEN_MARKER + it }
    }

    /** Ids of the accounts with channels that are off, failing or not loaded yet. */
    private fun missingChannelAccounts(): Set<String> {
        val loaded = _channels.value.mapTo(mutableSetOf()) { it.accountId }
        return _accounts.value
            .filter { (it.type is AccountType.M3U || it.type is AccountType.XtreamCodes) && it.id !in loaded }
            .mapTo(mutableSetOf()) { it.id }
    }

    /**
     * Accounts from [everyGroupExcept] that are loaded now, or deleted: their groups become part of the list, except the
     * names the user hid. False when there are none.
     */
    private fun showGroupsOfReturnedAccounts(): Boolean {
        val enabled = enabledGroups ?: return false
        if (accountsUnreadable != null) return false
        val missing = missingChannelAccounts()
        // Back, or deleted: then it has no channels below.
        val returned = enabled.filter { it.startsWith(ALL_SHOWN_MARKER) }.map { it.removePrefix(ALL_SHOWN_MARKER) }
            .filterTo(mutableSetOf()) { it !in missing }
        if (returned.isEmpty()) return false
        enabled.removeAll(returned.mapTo(mutableSetOf()) { ALL_SHOWN_MARKER + it })
        _channels.value.filter { it.accountId in returned && HIDDEN_MARKER + it.group !in enabled }
            .forEach { enabled.add(it.group) }
        if (enabled.none { it.startsWith(ALL_SHOWN_MARKER) }) enabled.removeAll { it.startsWith(HIDDEN_MARKER) }
        _enabledGroupNames.value = enabled.toSet()
        return true
    }

    suspend fun toggleGroupFavorite(groupName: String) {
        val remove = isGroupFavorite(groupName)
        storedStateRead.await()
        if (remove) favoriteGroupOrder.remove(groupName) else if (groupName !in favoriteGroupOrder) favoriteGroupOrder.add(groupName)
        _favoriteGroupNames.value = favoriteGroupOrder.toList()
        saveGroupSettings()
        rebuildGroups()
    }

    suspend fun updateFavoriteGroupOrder(order: List<String>) {
        storedStateRead.await()
        favoriteGroupOrder = order.toMutableList()
        _favoriteGroupNames.value = favoriteGroupOrder.toList()
        saveGroupSettings()
        rebuildGroups()
    }

    suspend fun setAllGroupsEnabled(enabled: Boolean) {
        storedStateRead.await()
        if (!enabled && refuseWhileAccountsUnreadable()) return
        enabledGroups = if (enabled) null else mutableSetOf()
        _enabledGroupNames.value = enabledGroups?.toSet()
        saveGroupSettings()
        rebuildGroups()
    }

    private fun useGroupSettings(settings: AppSettings) {
        enabledGroups = settings.enabledGroups?.toMutableSet()
        _enabledGroupNames.value = enabledGroups?.toSet()
        favoriteGroupOrder = settings.favoriteGroupOrder.toMutableList()
        _favoriteGroupNames.value = favoriteGroupOrder.toList()
    }

    private suspend fun saveGroupSettings() {
        if (groupSettingsUnread) {
            // Never save defaults over the stored choices: use those, if they can be read by now.
            persistenceService.loadSettingsResult().settings?.let {
                useGroupSettings(it)
                groupSettingsUnread = false
            }
            _error.value = "Could not save channel group settings."
            return
        }
        try {
            persistenceService.updateSettings { settings ->
                settings.copy(
                    enabledGroups = enabledGroups?.toSet(),
                    favoriteGroupOrder = favoriteGroupOrder.toList(),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            _error.value = "Could not save channel group settings."
        }
    }

    suspend fun loadXtreamEPGForChannel(channel: Channel) {
        val streamId = channel.xtreamStreamId ?: return
        // Only the owning account — never fall back to another provider's host/credentials.
        val account = _accounts.value.find { it.id == channel.accountId && it.isEnabled } ?: return
        val config = account.type as? AccountType.XtreamCodes ?: return

        try {
            // The parser drops ended programmes; publishEpg drops any that end while the request runs.
            val entries = xtreamApi.getShortEPG(streamId, config, clock())
            // A late reply must not bring back listings of an account removed, disabled or edited meanwhile.
            val current = _accounts.value.find { it.id == account.id }
            if (entries.isNotEmpty() && current?.isEnabled == true && current.type == account.type) {
                shortEpg[channel.epgKey()] = ShortGuide(channel, entries, account.type)
                publishEpg()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Silently fail — EPG is best-effort
        }
    }

    /**
     * Publishes [fullEpg] with the short guides merged in. Ended programmes are dropped, and this runs
     * again when the next one ends, so a finished short guide hides nothing.
     * Runs in [scope], so a caller cancelled meanwhile (another channel tuned) doesn't lose a stored
     * guide; one at a time, so an older map never replaces a newer one.
     */
    private suspend fun publishEpg() = scope.launch {
        epgPublishMutex.withLock {
            val now = clock()
            shortEpg.replaceAll { _, short -> short.copy(entries = short.entries.filter { it.end > now }) }
            shortEpg.values.removeAll { it.entries.isEmpty() }
            val full = fullEpg
            val owners = sharedEpgOwner
            val shorts = _accounts.value.flatMap { account -> shortEpg.values.filter { it.channel.accountId == account.id } }
            // Assigned there too: the flow compares the old and new maps.
            withContext(epgDispatcher) { _epgEntries.value = overlayShortGuides(full, owners, shorts) }
        }
        scheduleShortEpgExpiry()
    }.join()

    /** delay() stands still in deep sleep, so the wait checks the clock at least once a minute. */
    private fun scheduleShortEpgExpiry() {
        shortEpgExpiry?.cancel()
        val nextEnd = shortEpg.values.flatMap { it.entries }.minOfOrNull { it.end } ?: return
        shortEpgExpiry = scope.launch {
            while (clock() < nextEnd) delay((nextEnd - clock()).coerceIn(1, 60_000))
            publishEpg()
        }
    }

    private suspend fun loadEPG(generation: Long) {
        // Deleted, disabled or edited accounts lose their guide; everything else keeps its last good one.
        val freshGuides = mutableSetOf<String>() // accounts whose guide downloaded in this load
        epgByAccount.entries.retainAll { (id, cached) ->
            _accounts.value.any { it.id == id && it.isEnabled && it.type == cached.first }
        }
        for (account in _accounts.value.filter { it.isEnabled }) {
            if (generation != channelLoadGeneration.get()) return
            val url = when (val type = account.type) {
                is AccountType.M3U -> type.epgUrl
                // Full XMLTV EPG from the standard XC endpoint
                is AccountType.XtreamCodes ->
                    "${type.host.trimEnd('/')}/xmltv.php?username=${type.username}&password=${type.password}"
                // Subsonic/Navidrome and Audiobookshelf accounts have no EPG.
                is AccountType.Subsonic, is AccountType.Audiobookshelf -> null
            }
            if (url.isNullOrBlank()) continue
            try {
                val entries = epgParser.parse(url)
                if (generation != channelLoadGeneration.get()) return
                DebugLogger.log("Loaded ${entries.size} EPG channels for account=${account.id}", DebugLogger.Category.GENERAL)
                // Ignore a download for an account that was disabled, deleted or edited meanwhile;
                // an empty guide keeps the last good one.
                val current = _accounts.value.find { it.id == account.id }
                if (current?.isEnabled == true && current.type == account.type && entries.values.any { it.isNotEmpty() }) {
                    epgByAccount[account.id] = account.type to entries
                    freshGuides.add(account.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // EPG loading is best-effort; the last good guide (if any) stays, on-demand fallback still available
            }
        }

        if (generation != channelLoadGeneration.get()) return
        val allEntries = mutableMapOf<String, List<EPGEntry>>()
        val owners = mutableMapOf<String, String>()
        // Own entries under "<accountId>:<id>"; shared entries under the bare id, first account in list wins.
        for (account in _accounts.value) {
            val cached = epgByAccount[account.id] ?: continue
            for ((k, v) in cached.second) {
                if (v.isEmpty()) continue
                allEntries["${account.id}:$k"] = v
                if (owners.putIfAbsent(k, account.id) == null) allEntries[k] = v
            }
        }
        sharedEpgOwner = owners
        fullEpg = allEntries
        // As iOS setEPG: a short guide goes when a newly downloaded full guide covers its channel, or its account was
        // edited, disabled or deleted; a channel the guide does not cover keeps its listings.
        shortEpg.entries.removeAll { (key, short) ->
            val account = _accounts.value.find { it.id == short.channel.accountId }
            account?.isEnabled != true || account.type != short.type ||
                (account.id in freshGuides && allEntries[key].orEmpty().isNotEmpty())
        }
        publishEpg()
    }

    fun isTrackLoved(artist: String, title: String): Boolean {
        return _lovedTracks.value.any { it.artist == artist && it.title == title }
    }

    private suspend fun changeLovedTracks(change: (List<LovedTrack>) -> List<LovedTrack>) =
        changeSaved("loved songs", ::lovedTracksUnread) {
            val updated = change(_lovedTracks.value)
            persistenceService.saveLovedTracks(updated)
            _lovedTracks.value = updated
        }

    /**
     * A saved song's channel name that holds a playlist entry's login (saved before tkxx, when a shared stream could
     * be named `user:pass@host`) gets that entry's name, as the entry got (beads_adagio-uhoy). Checked whenever the
     * playlists change, so a crash or a failed save is put right at the next launch.
     * Not by a password alone, which a channel's name can hold ("radio").
     * ponytail: any entry's login, so an account channel whose name holds an entry's `user:password`, `user@host`
     * or address is renamed too.
     */
    private suspend fun renameLovedLoginNames(playlists: List<CustomPlaylist>) {
        val logins = playlists.flatMap { it.groups }.flatMap { it.entries }.filter { '@' in it.streamURL }
            .map { it.name to CustomPlaylistManager.loginPieces(it.streamURL, withPassword = false) }
        if (logins.isEmpty()) return
        fun newName(name: String) = logins.firstOrNull { (entryName, pieces) ->
            entryName != name && pieces.any { name.contains(it, ignoreCase = true) }
        }?.first
        if (_lovedTracks.value.none { newName(it.channelName) != null }) return
        changeLovedTracks { tracks -> tracks.map { t -> newName(t.channelName)?.let { t.copy(channelName = it) } ?: t } }
    }

    suspend fun toggleLovedTrack(track: TrackMetadata, channelName: String) = changeLovedTracks { tracks ->
        val existing = tracks.find { it.artist == track.artist && it.title == track.title }
        if (existing != null) {
            tracks.filter { it !== existing }
        } else {
            tracks + LovedTrack(
                artist = track.artist,
                title = track.title,
                album = track.album,
                albumArtURL = track.albumArtURL,
                channelName = channelName,
            )
        }
    }

    suspend fun removeLovedTrack(index: Int) =
        changeLovedTracks { tracks -> tracks.filterIndexed { i, _ -> i != index } }

    suspend fun reorderLovedTracks(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        changeLovedTracks { tracks -> tracks.toMutableList().apply { add(toIndex, removeAt(fromIndex)) } }
    }

    fun startTrackMetadataPolling(channel: Channel) {
        trackMetadataJob?.cancel()
        // A channel change drops the newly tuned channel's row from an earlier
        // visit, so an ad on its first fetch has nothing to hold and shows the
        // channel name (beads_adagio-ir7.5, iOS clears currentTrack).
        if (channel.id != currentMetadataChannel?.id) {
            _trackMetadata.value = _trackMetadata.value - channel.name
        }
        // Keep the tuned channel even while ineligible so selecting its raw
        // group can attach metadata immediately without a retune.
        currentMetadataChannel = channel
        val selectedGroups = _sxmChannelGroups.value.orEmpty()
        if (channel.group !in selectedGroups) {
            _trackMetadata.value = _trackMetadata.value - channel.name
            return
        }
        // Remember the channel even when no mapping exists yet — a late
        // station-list success re-attaches metadata for it via onMappingBuilt
        // (beads_adagio-59p.3.4).
        val stationId = sxmMetadataService.stationIdForChannel(channel.id)
        if (stationId == null) {
            DebugLogger.log("No SXM station mapping for channel id=${channel.id}", DebugLogger.Category.SXM)
            return
        }
        DebugLogger.log("Starting SXM metadata polling for channel id=${channel.id} → station='$stationId'", DebugLogger.Category.SXM)
        val generation = sxmRuntimeGeneration
        trackMetadataJob = scope.launch {
            while (true) {
                sxmMetadataService.getRecentTrack(stationId).onSuccess { track ->
                    if (generation != sxmRuntimeGeneration || channel.group !in _sxmChannelGroups.value.orEmpty()) {
                        return@onSuccess
                    }
                    val now = clock()
                    when {
                        track == null -> {
                            // Non-displayable cut / empty response — the source
                            // answered "nothing playing", so clear the display
                            // (ad break) instead of pinning the last song.
                            // Talk channels keep their last segment through the
                            // cut, up to the hold limit (beads_adagio-ir7.5).
                            val hold = SxmAdHold.shouldHold(
                                sxmMetadataService.isNonMusicChannel(channel.id), lastRealSeen[channel.id], now,
                            )
                            if (!hold && channel.name in _trackMetadata.value) {
                                DebugLogger.log("Track cleared (commercial break?)", DebugLogger.Category.SXM)
                                _trackMetadata.value = _trackMetadata.value - channel.name
                            }
                        }
                        isStreamUrlFilename(track.title, channel.streamURL) -> {
                            // beads_adagio-59p.3.5: never surface the stream
                            // URL's filename (e.g. "20998.ts") as a track title.
                            DebugLogger.log("Rejected stream-URL filename as title", DebugLogger.Category.SXM)
                        }
                        else -> {
                            lastRealSeen[channel.id] = now
                            DebugLogger.log("SXM track: ${track.artist} - ${track.title}", DebugLogger.Category.SXM)
                            _trackMetadata.value = _trackMetadata.value + (channel.name to track)
                        }
                    }
                }
                // Fetch failure keeps the last shown track (network blip ≠ ad break).
                delay(AppSettings.clampSxmPollInterval(sxmPollIntervalSeconds) * 1000L)
            }
        }
    }

    fun stopTrackMetadataPolling() {
        trackMetadataJob?.cancel()
        trackMetadataJob = null
        currentMetadataChannel = null
    }

    /**
     * Restart the active now-playing poll so a changed interval applies
     * immediately instead of after one more old-interval tick
     * (beads_adagio-59p.3.2). No-op when nothing is being polled.
     */
    fun sxmPollIntervalChanged() {
        if (trackMetadataJob?.isActive == true) {
            currentMetadataChannel?.let { startTrackMetadataPolling(it) }
        }
    }

    /**
     * Called when the user changes the SXM metadata source in Settings
     * (beads_adagio-59p.3.1): stop polling, drop stale-source metadata and
     * history, re-match against the new source. The live channel resumes via
     * the onMappingBuilt late-attach — currentMetadataChannel is intentionally
     * kept across the switch for exactly that.
     */
    fun sxmSourceChanged(newSource: SXMMetadataSource) {
        sxmRuntimeGeneration += 1
        invalidateSxmRuntime(keepCurrentChannel = true, bumpGeneration = false)
        sxmMetadataService.sourceChanged(newSource)
    }

    suspend fun updateSxmChannelGroups(groupNames: Set<String>): Result<Unit> {
        return sxmSelectionMutex.withLock {
            applyAndSaveSxmChannelGroups(groupNames)
        }
    }

    suspend fun toggleSxmChannelGroup(groupName: String): Result<Unit> = sxmSelectionMutex.withLock {
        val current = _sxmChannelGroups.value.orEmpty()
        applyAndSaveSxmChannelGroups(
            if (groupName in current) current - groupName else current + groupName,
        )
    }

    fun requestToggleSxmChannelGroup(groupName: String) {
        scope.launch { toggleSxmChannelGroup(groupName) }
    }

    private suspend fun applyAndSaveSxmChannelGroups(groupNames: Set<String>): Result<Unit> {
        val previous = _sxmChannelGroups.value
        _sxmSelectionSaveError.value = null
        _sxmChannelGroups.value = groupNames
        rematchSxmChannels()
        return try {
            persistenceService.updateSettings { it.copy(sxmChannelGroups = groupNames) }
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _sxmChannelGroups.value = previous
            _sxmSelectionSaveError.value = "Could not save selection. Your previous selection was restored."
            rematchSxmChannels()
            Result.failure(error)
        }
    }

    fun clearSxmSelectionSaveError() {
        _sxmSelectionSaveError.value = null
    }

    fun retrySxmSelectionMigration() {
        _sxmSelectionSaveError.value = null
        scope.launch {
            val settingsResult = persistenceService.loadSettingsResult()
            if (settingsResult is SettingsLoadResult.Failure) {
                settingsReadyForMigration = false
                _sxmSelectionSaveError.value = "Settings could not be loaded. SiriusXM group migration is paused."
                return@launch
            }
            settingsReadyForMigration = true
            _sxmChannelGroups.value = settingsResult.settings?.sxmChannelGroups
            refreshRawInventoryAndSxm()
        }
    }

    suspend fun retrySxmChannelGroupInventory() {
        customPlaylistManager.retryLoad()
        loadAllChannels()
    }

    private fun rebuildGroups() {
        // Hiding is by real group (as on iOS), whatever the display grouping: the
        // saved names must be group names, never account or source labels.
        val allGrouped = _channels.value.groupBy { it.group }
        _allGroupNames.value = allGrouped.keys

        val visible = if (enabledGroups != null) {
            _channels.value.filter { it.group in enabledGroups!! }
        } else {
            _channels.value
        }
        _groupChannelCounts.value = allGrouped.mapValues { (_, channels) -> channels.size }
        _customGroupChannelCounts.value = customChannels().groupingBy { it.group }.eachCount()
        _groups.value = orderGroups(providerGroups(visible, groupingMode))
        _groupsWithCustom.value = groupsWithCustom(visible, allGrouped.keys, groupingMode)
        _carGroups.value = if (groupingMode == ChannelGroupingMode.ALL_GROUPS) _groupsWithCustom.value
            else groupsWithCustom(visible, allGrouped.keys, ChannelGroupingMode.ALL_GROUPS)
    }

    private fun providerGroups(visible: List<Channel>, mode: ChannelGroupingMode) =
        visible.groupBy { groupKey(it, it.accountName, mode) }.map { (name, channels) -> ChannelGroup(name, sortChannels(channels)) }

    /** [visible] provider channels in [mode]'s groups, with the custom playlist channels; [realGroups]: hidden ones too. */
    private fun groupsWithCustom(visible: List<Channel>, realGroups: Set<String>, mode: ChannelGroupingMode): List<ChannelGroup> {
        val providerGroups = providerGroups(visible, mode)
        val providerNames = providerGroups.mapTo(HashSet()) { it.name }
        // As on iOS, a custom channel's provider is its playlist (CustomPlaylistEntry.asChannel).
        val custom = customPlaylistManager.playlists.value.flatMap { playlist ->
            playlist.groups.flatMap { group ->
                group.entries.map { entry ->
                    val channel = entry.asChannel(group.name)
                    groupKey(channel, playlist.name, mode) to channel.copy(isFavorite = favoriteKey(channel) in _favoriteKeys.value)
                }
            }
        }.groupBy({ it.first }, { it.second })
        // As on iOS: a custom-only group is ordered like any other (favourites, then the group
        // sort; playlist order after the provider's in account order). Only a hidden group's
        // custom part goes after everything, in playlist order.
        val (hiddenParts, customOnly) = (custom - providerNames)
            .map { (name, channels) -> ChannelGroup(name, sortChannels(channels)) }
            .partition { mode == ChannelGroupingMode.ALL_GROUPS && it.name in realGroups }
        return orderGroups(
            providerGroups.map { group ->
                custom[group.name]?.let { group.copy(channels = sortChannels(group.channels + it)) } ?: group
            } + customOnly,
        ) + hiddenParts
    }

    /** The list group of a channel, as iOS `Channel.providerGroupKey` / `sourceGroupKey`. */
    private fun groupKey(channel: Channel, provider: String?, mode: ChannelGroupingMode = groupingMode): String = when (mode) {
        ChannelGroupingMode.ALL_GROUPS -> channel.group
        ChannelGroupingMode.BY_PROVIDER -> provider ?: "Unknown Provider"
        ChannelGroupingMode.BY_SOURCE -> "${provider ?: "Unknown"}$SOURCE_SEPARATOR${channel.group}"
    }

    /** Favourite groups first in their saved order, then the rest by the group sort (stable). */
    private fun orderGroups(groups: List<ChannelGroup>): List<ChannelGroup> {
        val sorted = when (groupSortMode) {
            SortMode.ACCOUNT_ORDER -> groups
            SortMode.NATURAL -> groups.sortedByName(natural = true) { it.name }
            SortMode.ALPHABETICAL -> groups.sortedByName { it.name }
        }
        val (favorites, rest) = sorted.partition { it.name in favoriteGroupOrder }
        return favorites.sortedBy { favoriteGroupOrder.indexOf(it.name) } + rest
    }

    private fun sortChannels(channels: List<Channel>): List<Channel> = when (sortMode) {
        SortMode.ACCOUNT_ORDER -> channels
        SortMode.NATURAL -> channels.sortedByName(natural = true) { strippedName(it.name) }
        SortMode.ALPHABETICAL -> channels.sortedByName { strippedName(it.name) }
    }

    private fun customChannels(): List<Channel> = rawCustomChannels(customPlaylistManager.playlists.value)

    private fun refreshRawInventoryAndSxm(generation: Long = channelLoadGeneration.get()) {
        if (generation != channelLoadGeneration.get()) return
        if (!providerInventoryLoaded || !customPlaylistManager.isLoaded.value) {
            _rawChannelGroupInventory.value = RawChannelGroupInventory.Loading
            rematchSxmChannels()
            return
        }
        val customPlaylists = customPlaylistManager.playlists.value
        val counts = rawChannelGroupCounts(rawProviderChannels, customPlaylists)
        val inventoryErrors = channelLoadErrors + listOfNotNull(customPlaylistManager.loadError.value)
        val inventory = when {
            inventoryErrors.isNotEmpty() -> RawChannelGroupInventory.PartialFailure(
                groupCounts = counts,
                message = inventoryErrors.joinToString("\n"),
            )
            channelAccountCount == 0 && counts.isEmpty() -> RawChannelGroupInventory.NoAccounts
            else -> RawChannelGroupInventory.Complete(counts)
        }
        _rawChannelGroupInventory.value = inventory

        if (inventory is RawChannelGroupInventory.Complete &&
            _sxmChannelGroups.value == null &&
            settingsReadyForMigration &&
            sxmMigrationJob?.isActive != true
        ) {
            val migrated = SxmChannelGroupPolicy.legacySelection(inventory.groupCounts.keys)
            sxmMigrationJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                sxmSelectionMutex.withLock {
                    if (generation != channelLoadGeneration.get() || _sxmChannelGroups.value != null) return@withLock
                    try {
                        persistenceService.updateSettings { it.copy(sxmChannelGroups = migrated) }
                        if (generation != channelLoadGeneration.get()) return@withLock
                        _sxmChannelGroups.value = migrated
                        rematchSxmChannels()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        _sxmSelectionSaveError.value = "Could not save the migrated SiriusXM group selection."
                    }
                }
            }
        }
        rematchSxmChannels()
    }

    private fun rematchSxmChannels() {
        invalidateSxmRuntime(keepCurrentChannel = true)
        sxmMetadataService.matchChannels(
            channels = _channels.value + customChannels(),
            selectedGroups = _sxmChannelGroups.value.orEmpty(),
            sortPrefixes = sortPrefixes,
        )
    }

    private fun invalidateSxmRuntime(
        keepCurrentChannel: Boolean,
        bumpGeneration: Boolean = true,
    ) {
        if (bumpGeneration) sxmRuntimeGeneration += 1
        trackMetadataJob?.cancel()
        trackMetadataJob = null
        feedJob?.cancel()
        feedJob = null
        hasSxmChannels = false
        lastRealSeen.clear()
        feedLastRealSeen.clear()
        _trackMetadata.value = emptyMap()
        _feedMetadata.value = emptyMap()
        if (!keepCurrentChannel) currentMetadataChannel = null
    }

    private fun strippedName(name: String): String {
        var result = name
        for (prefix in sortPrefixes) {
            if (result.startsWith(prefix, ignoreCase = true)) {
                result = result.substring(prefix.length)
                break
            }
        }
        return result
    }

    /**
     * What a favourite is known by: the channel's ID, of its account (beads_adagio-bxtw). A copy in the user's
     * playlist is its channel's favourite, as when both had one `name|stream address`.
     */
    fun favoriteKey(channel: Channel): String = if (favoritesByAddress) {
        oldKeys(channel).firstOrNull { it in _favoriteKeys.value } ?: oldFavoriteKey(channel)
    } else {
        sourceKey(channel) ?: channel.id
    }

    /** [favoriteKey] of a stored favourite: an old key as written. */
    private fun storedKey(entry: String) = if (favoritesByAddress) entry else favoriteId(entry)

    /** The channel a playlist entry was copied from, where it is now when its account was added again. */
    private fun sourceKey(channel: Channel): String? = favoriteSource(channel)?.let { formerFavoriteIds[it] ?: it }

    private fun channelFinder(channel: Channel): String? =
        channelFinder(channel, _accounts.value.find { it.id == channel.accountId }?.let(::loginOf))

    /** [channelFinder] for many channels: each account's login looked up, and hashed, once. */
    private fun channelFinders(): (Channel) -> String? {
        val logins = _accounts.value.associate { it.id to loginOf(it) }
        val hashes = HashMap<Pair<String, String>, String>()
        return { channel ->
            channelFinder(channel, logins[channel.accountId]) { host, login -> hashes.getOrPut(host to login) { loginHash(host, login) } }
        }
    }

    /** The channel a playlist entry was copied from. ponytail: a scan of the playlists, which are small. */
    private fun favoriteSource(channel: Channel): String? = if (channel.accountId != null) null else
        customPlaylistManager.playlists.value.firstNotNullOfOrNull { playlist ->
            playlist.groups.firstNotNullOfOrNull { group -> group.entries.firstOrNull { it.id == channel.id } }
        }?.sourceChannelID
}

private const val SOURCE_SEPARATOR = " \u2014 "

// parity-3c9: a "." separates only when no digit follows, so "24.7 News" stays whole.
private val NUMBER_PREFIX = Regex("""^\d+\s*(?:[|:\-]|\.(?!\d))+\s*""")

internal fun stripNumberPrefix(name: String) = name.replace(NUMBER_PREFIX, "")
