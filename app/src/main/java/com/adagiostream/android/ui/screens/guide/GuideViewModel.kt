package com.adagiostream.android.ui.screens.guide

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.player.VLCPlayerWrapper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A single channel's row in the multi-channel guide: current program + a short look-ahead. */
data class GuideChannelInfo(
    val channel: Channel,
    val current: EPGEntry?,
    val upcoming: List<EPGEntry>,
)

data class GuideGroup(
    val name: String,
    val channels: List<GuideChannelInfo>,
)

/**
 * Backs the full multi-channel EPG guide screen (Android port of iOS's channel-list-with-programs
 * guide). Reuses [AccountManager]'s existing channel/EPG data — no new data plumbing.
 */
@HiltViewModel
class GuideViewModel @Inject constructor(
    private val accountManager: AccountManager,
    private val vlcPlayer: VLCPlayerWrapper,
) : ViewModel() {

    val isLoading: StateFlow<Boolean> = accountManager.isLoading
    val loadError: StateFlow<String?> = accountManager.loadError
    val providerGroupCount: StateFlow<Int> = accountManager.groupChannelCounts
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    // Ticks periodically so the "now" line (current/upcoming program selection) stays fresh as
    // time passes, without requiring the user to leave and re-enter the screen.
    private val clock: Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(CLOCK_TICK_MS)
        }
    }

    // Built on Default: every guide change and clock tick walks every channel (beads_adagio-b4ud).
    val groups: StateFlow<List<GuideGroup>> = combine(
        accountManager.groupsWithCustom,
        accountManager.epgEntries,
        clock,
    ) { groups, epg, now ->
        groups.map { group ->
            GuideGroup(
                name = group.name,
                channels = group.channels.map { channel ->
                    buildChannelInfo(channel, epg.epgFor(channel).orEmpty(), now)
                },
            )
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refresh() {
        viewModelScope.launch {
            accountManager.loadAllChannels()
        }
    }

    /** Tunes to [channel] within [groupChannels], the group the user tapped (as Live does). */
    fun playChannel(channel: Channel, groupChannels: List<Channel>) {
        vlcPlayer.setChannelList(groupChannels)
        vlcPlayer.play(channel)
    }

    companion object {
        internal const val UPCOMING_LIMIT = 3
        private const val CLOCK_TICK_MS = 30_000L

        /** Pure selection logic: which entry is airing now, and what's coming up next. */
        internal fun buildChannelInfo(
            channel: Channel,
            entries: List<EPGEntry>,
            now: Long,
        ): GuideChannelInfo {
            val current = entries.firstOrNull { now >= it.start && now < it.end }
            val upcoming = entries
                .filter { it.start > now }
                .sortedBy { it.start }
                .take(UPCOMING_LIMIT)
            return GuideChannelInfo(channel = channel, current = current, upcoming = upcoming)
        }
    }
}
