package com.adagiostream.android.model

import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeEndBehavior
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeOrder
import com.adagiostream.android.service.player.RepeatMode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.math.BigInteger
import java.text.CollationKey
import java.text.Collator

@Serializable
data class AppSettings(
    val setupCompleted: Boolean = false,
    val bufferDurationSeconds: Int = 5,
    /**
     * Live radio plays through our own capture, so a pause keeps up to 2 minutes (beads_adagio-6ir).
     * Off = libVLC opens stations itself, for a provider our requests don't work with.
     */
    val saveAudioWhenPaused: Boolean = true,
    val appearanceMode: AppearanceMode = AppearanceMode.SYSTEM,
    val textSizeMode: TextSizeMode = TextSizeMode.M,
    /** Provider order on a new install, as iOS (parity-74c). Settings saved without one read as A-Z: see PersistenceService. */
    val sortMode: SortMode = SortMode.ACCOUNT_ORDER,
    val groupSortMode: SortMode = SortMode.ACCOUNT_ORDER,
    val sortPrefixes: List<String> = listOf("Radio: ", "TV: "),
    val debugLoggingEnabled: Boolean = false,
    val startupStreamID: String? = null,
    /** What plays when Android Auto reconnects (parity-t68.14, iOS: `carPlayReconnectResume`). */
    val carResume: CarResume = CarResume.OFF,
    /** The channel for [CarResume.SPECIFIC_STATION]. Kept when it goes away or another option is chosen. */
    val carResumeStation: CarResumeStation? = null,
    val enabledGroups: Set<String>? = null,
    val favoriteGroupOrder: List<String> = emptyList(),
    val artworkDisplayMode: ArtworkDisplayMode = ArtworkDisplayMode.COVER_ART,
    val espnPollingIntervalSeconds: Int = 15,
    val channelGroupingMode: ChannelGroupingMode = ChannelGroupingMode.ALL_GROUPS,
    /**
     * Android Auto browse-root ordering when a Subsonic account is configured
     * (baw.7.1, iOS parity: `CarPlaySourceOrder`). Only surfaced in Settings
     * when a Subsonic account exists.
     */
    val autoSourceOrder: AutoSourceOrder = AutoSourceOrder.STREAMING_FIRST,
    /**
     * Persisted library-playback shuffle/repeat state (baw.9.4).
     *
     * [MusicQueueManager][com.adagiostream.android.service.player.MusicQueueManager]
     * previously held these only in memory, so they reset every app restart.
     * Restored by [MusicPlaybackCoordinator][com.adagiostream.android.service.player.MusicPlaybackCoordinator]
     * on construction and saved whenever the user changes either. Radio
     * playback is unaffected — it never reads these fields.
     */
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.Off,
    /**
     * Offline mode (baw.12) — mirrors the iOS `AppSettings.offlineMode` toggle.
     *
     * When `true`, the Music tab shows only downloaded tracks and fires no
     * network browse/search requests. Radio/live tabs are unaffected.
     */
    val offlineMode: Boolean = false,
    /**
     * One-time "We Reorganized" tip flag (beads_adagio-15x.4).
     *
     * `false` until the dialog explaining the Favorites→pinned, Loved→tab and
     * new Library tab moves has been shown once; then persisted `true` forever.
     * Note: this can't cheaply distinguish an upgrading user from a fresh
     * install (both reach `setupCompleted == true` the same way), so the tip
     * is shown once to everyone — PO-accepted per beads_adagio-15x.4.
     */
    val hasSeenTabReorgTip: Boolean = false,
    /**
     * Which third-party API supplies SiriusXM now-playing metadata
     * (beads_adagio-59p.3.1, iOS parity: `SXMMetadataSource`). Defaults to
     * StellarTunerLog; a garbage stored value also falls back there (see
     * [SXMMetadataSourceSerializer]).
     */
    val sxmMetadataSource: SXMMetadataSource = SXMMetadataSource.STELLARTUNERLOG,
    /**
     * Foreground tuned-channel now-playing poll interval in seconds
     * (beads_adagio-59p.3.2, iOS parity: `SXMPollInterval`). One shared value
     * across both metadata sources. Consumers clamp via
     * [clampSxmPollInterval] so a hand-edited settings file can't produce a
     * runaway timer.
     */
    val sxmPollIntervalSeconds: Int = SXM_POLL_INTERVAL_DEFAULT,
    /**
     * Exact raw channel-group names eligible for SiriusXM metadata. `null` is
     * reserved for an upgraded install waiting for its one-time migration;
     * an empty set is an initialized choice that disables all SXM requests.
     */
    val sxmChannelGroups: Set<String>? = emptySet(),
    /**
     * Whether a live ESPN game outranks SiriusXM track metadata on the
     * now-playing display for a channel carrying that game
     * (beads_adagio-59p.3.3, iOS parity: `SXMSportsPriority`). Default true so
     * sports channels show scores out of the box.
     */
    val preferLiveScoresOverMetadata: Boolean = true,
    /**
     * Audiobook playback speed (beads_adagio-59p.1.5) — persisted so a book
     * resumes at the listener's chosen rate. Clamped to 0.5–3.0 by
     * [com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator];
     * the UI offers the iOS-parity steps 0.75/1.0/1.25/1.5/1.75/2.0/3.0.
     */
    val audiobookSpeed: Float = 1.0f,
    /**
     * Podcast episode list order (beads_adagio-59p.2.1, iOS parity:
     * `podcastEpisodeSortOrder`). Drives every episode list (By Show, Recent
     * Episodes) and, in 59p.2.2, the auto-play-next walk direction — all via
     * the one shared
     * [sortedEpisodes][com.adagiostream.android.service.audiobookshelf.sortedEpisodes]
     * seam.
     */
    val podcastEpisodeSortOrder: PodcastEpisodeOrder = PodcastEpisodeOrder.NEWEST_FIRST,
    /**
     * What plays when a podcast episode ends (beads_adagio-59p.2.2, iOS
     * parity: `podcastEpisodeEndBehavior`). Defaults to Next Unplayed — the
     * iOS default; a garbage stored value also falls back there (see
     * [com.adagiostream.android.service.audiobookshelf.PodcastEpisodeEndBehaviorSerializer]).
     */
    val podcastEpisodeEndBehavior: PodcastEpisodeEndBehavior = PodcastEpisodeEndBehavior.NEXT_UNPLAYED,
    /**
     * Delete a downloaded episode's local copy when it finishes playing
     * naturally (beads_adagio-59p.2.3, iOS parity: `autoDeleteEpisodeAfterPlayed`).
     * Default OFF; only fires on a natural file-ended finish (never on user
     * stop), and only for episodes — books are untouched.
     */
    val autoDeleteEpisodeAfterPlayed: Boolean = false,
) {
    companion object {
        /** Buffer Duration choices in seconds, iOS parity (parity-t68.62). */
        val BUFFER_SECONDS = 2..15

        /** Poll interval choices surfaced in Settings (beads_adagio-59p.3.2). */
        val SXM_POLL_INTERVAL_OPTIONS = listOf(10, 15, 20, 25, 30, 35, 40, 45)
        const val SXM_POLL_INTERVAL_DEFAULT = 30

        /** Clamp a stored poll interval into the allowed 10–45s range. */
        fun clampSxmPollInterval(seconds: Int): Int =
            seconds.coerceIn(SXM_POLL_INTERVAL_OPTIONS.first(), SXM_POLL_INTERVAL_OPTIONS.last())
    }
}

object SxmChannelGroupPolicy {
    private val legacyMatcher = Regex("(?i)\\b(siriusxm|sirius\\s*xm|sxm|sirius|xm)\\b")

    fun legacySelection(rawGroupNames: Set<String>): Set<String> =
        rawGroupNames.filterTo(linkedSetOf()) { legacyMatcher.containsMatchIn(it) }

    /** A null inventory means loading was absent, failed, or partial. */
    fun migrateIfNeeded(
        currentSelection: Set<String>?,
        completeRawGroupNames: Set<String>?,
    ): Set<String>? = when {
        currentSelection != null -> currentSelection
        completeRawGroupNames == null -> null
        else -> legacySelection(completeRawGroupNames)
    }
}

/**
 * SiriusXM metadata source (beads_adagio-59p.3.1). Serial names match the iOS
 * raw values ("xmplaylist" / "stellartunerlog") so exports stay comparable.
 */
@Serializable(with = SXMMetadataSourceSerializer::class)
enum class SXMMetadataSource(val serialName: String, val displayName: String) {
    XMPLAYLIST("xmplaylist", "xmplaylist.com"),
    STELLARTUNERLOG("stellartunerlog", "StellarTunerLog"),
}

/**
 * Tolerant serializer: an unknown/garbage stored value decodes to the default
 * (StellarTunerLog) instead of failing the whole [AppSettings] decode — which
 * would silently reset every setting to defaults.
 */
object SXMMetadataSourceSerializer : KSerializer<SXMMetadataSource> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("SXMMetadataSource", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: SXMMetadataSource) =
        encoder.encodeString(value.serialName)

    override fun deserialize(decoder: Decoder): SXMMetadataSource {
        val raw = decoder.decodeString()
        return SXMMetadataSource.entries.firstOrNull { it.serialName == raw }
            ?: SXMMetadataSource.STELLARTUNERLOG
    }
}

@Serializable
enum class ArtworkDisplayMode(val displayName: String) {
    COVER_ART("Cover Art"),
    CHANNEL_LOGO("Channel Logo"),
}

@Serializable
enum class SortMode(val displayName: String) {
    @SerialName("PROVIDER_ORDER")
    ACCOUNT_ORDER("Account Order"),
    NATURAL("Natural"),
    ALPHABETICAL("A-Z"),
}

/**
 * Sorted by [name] in the device language's order, case ignored, "é" next to "e" (parity-efn): as iOS
 * `localizedCaseInsensitiveCompare`, or with [natural] `localizedStandardCompare`, where runs of digits compare as
 * numbers ("2" before "10"). Stable. Each name is keyed once, not on every compare: lists run to 10k+ channels.
 */
fun <T> List<T>.sortedByName(natural: Boolean = false, name: (T) -> String): List<T> {
    val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
    if (!natural) return map { it to collator.getCollationKey(name(it)) }.sortedBy { it.second }.map { it.first }
    val keyed = map { item ->
        item to digitRuns.findAll(name(item)).map { NameChunk(it.value.toBigIntegerOrNull(), collator.getCollationKey(it.value)) }.toList()
    }
    return keyed.sortedWith { (_, a), (_, b) ->
        for (i in 0 until minOf(a.size, b.size)) {
            val cmp = a[i].compareTo(b[i])
            if (cmp != 0) return@sortedWith cmp
        }
        a.size - b.size
    }.map { it.first }
}

private val digitRuns = Regex("\\d+|\\D+")

private class NameChunk(val number: BigInteger?, val text: CollationKey) : Comparable<NameChunk> {
    override fun compareTo(other: NameChunk): Int =
        if (number != null && other.number != null) number.compareTo(other.number) else text.compareTo(other.text)
}

@Serializable
enum class AppearanceMode {
    SYSTEM,
    LIGHT,
    DARK,
}

@Serializable
enum class ChannelGroupingMode(val displayName: String) {
    ALL_GROUPS("All Groups"),
    BY_PROVIDER("By Provider"),
    BY_SOURCE("By Source"),
}

/** Android Auto browse-root section order (baw.7.1, iOS parity: `CarPlaySourceOrder`). */
@Serializable
enum class AutoSourceOrder(val displayName: String) {
    STREAMING_FIRST("Streaming First"),
    MUSIC_FIRST("Music First"),
}

/** Android Auto's On Reconnect setting. */
@Serializable
enum class CarResume(val displayName: String) {
    OFF("Off"),
    LAST_PLAYED("Last Played"),
    SPECIFIC_STATION("Specific Station"),
}

/** [name] is what the setting shows while the channel isn't loaded, or is gone. */
@Serializable
data class CarResumeStation(val id: String, val name: String)

@Serializable
enum class TextSizeMode(val scaleFactor: Float, val displayName: String) {
    XS(0.8f, "Extra Small"),
    S(0.9f, "Small"),
    M(1.0f, "Medium"),
    L(1.1f, "Large"),
    XL(1.2f, "Extra Large"),
    XXL(1.25f, "XXL"),
    XXXL(1.3f, "XXXL"),
    ACCESSIBILITY_1(1.4f, "Accessibility 1"),
    ACCESSIBILITY_2(1.6f, "Accessibility 2"),
    ACCESSIBILITY_3(1.8f, "Accessibility 3"),
}
