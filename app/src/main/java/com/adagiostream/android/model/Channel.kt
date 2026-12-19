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
)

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
