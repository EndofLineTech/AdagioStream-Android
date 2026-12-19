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
) {
    /**
     * The same stream in another group or playlist, which may give it its own id. Or the same id, as on
     * iOS, since a refresh can change the URL; per account, because Xtream ids repeat across accounts.
     */
    fun isSameStation(other: Channel): Boolean =
        streamURL == other.streamURL || (id == other.id && accountId == other.accountId)
}

/** EPG map key scoped to the owning account, so accounts sharing an epg id keep their own programmes. */
fun Channel.epgKey(): String = "$accountId:${epgChannelID ?: id}"

/** The account's own programmes first, else the shared entries under the bare id (see AccountManager.loadEPG). */
fun Map<String, List<EPGEntry>>.epgFor(channel: Channel): List<EPGEntry>? =
    get(channel.epgKey()) ?: get(channel.epgChannelID ?: channel.id)
