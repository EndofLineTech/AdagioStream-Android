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

/** EPG map key scoped to the owning account, so accounts sharing an epg id keep their own programmes. */
fun Channel.epgKey(): String = "$accountId:${epgChannelID ?: id}"

/**
 * The account's own programmes first; falls back to the unscoped key, which only M3U EPG sources
 * write, so one XMLTV URL can still serve channels from several accounts.
 */
fun Map<String, List<EPGEntry>>.epgFor(channel: Channel): List<EPGEntry>? =
    get(channel.epgKey()) ?: get(channel.epgChannelID ?: channel.id)
