package com.adagiostream.android.model

import kotlinx.serialization.Serializable

@Serializable
data class Channel(
    val id: String,
    val name: String,
    val streamURL: String,
    val logoURL: String? = null,
    val group: String,
    val epgChannelID: String? = null,
    val isFavorite: Boolean = false,
    val xtreamStreamId: Long? = null,
    val accountName: String? = null,
    // Owning Account.id; null for channels not loaded from a provider.
    val accountId: String? = null,
    /**
     * beads_adagio-fgnl: for an M3U channel without a tvg-id, the ID the release before gave it, of `name|stream
     * address`, so login-derived: only to move stored keys to [id]. In memory only, never logged or stored.
     */
    @kotlinx.serialization.Transient val legacyId: String? = null,
    /**
     * beads_adagio-c56r: the name saved favourites know an M3U channel by (tvg-name first, as its ID is hashed), when
     * it is not [name], the comma text shown since. Use [keyName] in what is stored. Not serialized: Channel is not.
     */
    @kotlinx.serialization.Transient val keyName: String? = null,
) {
    /**
     * The same stream in another group or playlist, which may give it its own id. Or the same id, as on
     * iOS, since a refresh can change the URL; per account, because Xtream ids repeat across accounts.
     */
    /** What stored favourite keys hold as the name: [keyName], else [name]. */
    val storedName: String get() = keyName ?: name

    fun isSameStation(other: Channel): Boolean =
        streamURL == other.streamURL || (id == other.id && accountId == other.accountId)
}

/** The provider's guide id; null when missing or empty. Only these ids are shared between accounts. */
internal val Channel.sharedGuideId: String? get() = epgChannelID?.ifBlank { null }

/**
 * EPG map key scoped to the owning account, so accounts sharing an epg id keep their own programmes.
 * "stream:<streamId>" stands in for a missing guide id; the prefix keeps it from matching a guide "42".
 */
fun Channel.epgKey(): String = "$accountId:${sharedGuideId ?: "stream:${xtreamStreamId ?: id}"}"

/** The account's own programmes first, else the shared entries under the bare id (see AccountManager.loadEPG). */
fun Map<String, List<EPGEntry>>.epgFor(channel: Channel): List<EPGEntry>? =
    get(channel.epgKey()) ?: channel.sharedGuideId?.let(::get)
