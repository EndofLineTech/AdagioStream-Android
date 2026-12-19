package com.adagiostream.android.service.player

import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VLCPlayerWrapper(
    private val context: Context,
    initialBufferSeconds: Int = 10,
    val castManager: CastManager,
) : LibraryTrackPlayer, AudiobookFilePlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _playbackState = kotlinx.coroutines.flow.MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val playbackState: kotlinx.coroutines.flow.StateFlow<PlaybackState> = _playbackState

    private val _currentChannel = kotlinx.coroutines.flow.MutableStateFlow<Channel?>(null)
    val currentChannel: kotlinx.coroutines.flow.StateFlow<Channel?> = _currentChannel

    // PlaybackSource seam (baw.3.7). Today only Radio is ever assigned — it
    // mirrors _currentChannel during live playback. baw.3.2 will assign Library
    // when a track is played. getState() and the EndReached handler branch on
    // this via PlaybackContract; a null source is treated as live (conservative).
    private val _playbackSource = kotlinx.coroutines.flow.MutableStateFlow<PlaybackSource?>(null)
    val playbackSource: kotlinx.coroutines.flow.StateFlow<PlaybackSource?> = _playbackSource

    /**
     * Invoked when a [PlaybackSource.Library] track ends naturally (libVLC
     * EndReached + AutoAdvance policy). Wired by baw.3.2 to advance the queue.
     * Null / unused while only live radio plays.
     */
    var onLibraryTrackEnded: (() -> Unit)? = null

    /**
     * Invoked when a [PlaybackSource.Audiobook] FILE ends naturally
     * (beads_adagio-59p.1.5). The AudiobookPlaybackCoordinator chains the next
     * file on the book's timeline (or finishes the book).
     */
    var onAudiobookFileEnded: (() -> Unit)? = null

    private val _bitrateKbps = kotlinx.coroutines.flow.MutableStateFlow(0f)
    val bitrateKbps: kotlinx.coroutines.flow.StateFlow<Float> = _bitrateKbps

    private val _streamStartedAt = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    val streamStartedAt: kotlinx.coroutines.flow.StateFlow<Long?> = _streamStartedAt

    var channelList: List<Channel> = emptyList()
        private set

    var bufferDurationSeconds: Int = initialBufferSeconds
        private set

    private var libVLC: LibVLC = buildLibVLC()
    private var mediaPlayer: MediaPlayer = VlcFactory.mediaPlayer(libVLC)
    private var bitrateJob: Job? = null
    private var peakBitrateKbps: Float = 0f
    private var isSwitchingChannels: Boolean = false
    // Playlist levels expanded this play (te9); reset by every play entry point.
    private var playlistExpansions = 0
    // Entry the last te9 expansion opened, reset with [playlistExpansions] (beads_adagio-4f3):
    // time-shift and Cast use it instead of the playlist URL, via [liveStreamUrl]. Bound to the
    // channel URL it was resolved for, so it never leaks onto another station (e.g. during the
    // play() debounce, where _currentChannel already moved on): first = channel URL, second = entry.
    private var resolvedStreamUrl: Pair<String, String>? = null

    // beads_adagio-ir7.17 threading rule. libVLC 3.x stop()/release() join the input
    // thread (up to ~5 s on a dead RTSP host), so EVERY MediaPlayer/LibVLC command
    // (stop, setMedia, play, pause, setTime, setRate, setVolume, release) runs on
    // [playerThread], in submission order. Main owns all state and only does
    // non-blocking reads: isPlaying (state lock), getMedia (Java monitor) + stats
    // (item lock). time/length take the input lock a stop holds, so they go through
    // [playerTimeMs]/[playerLengthMs], which skip the native read while stale.
    // Boundaries take the same Handler + Dispatchers.Main hops as events (attachEventListener).
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playerThread = VlcPlayerThread { mainHandler.post { scope.launch { it() } } }
    private val gens = playerThread.gens

    // Time-shift tracking
    private val _timeShiftMs = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val timeShiftMs: kotlinx.coroutines.flow.StateFlow<Long> = _timeShiftMs
    private var pausedAtSystemTime: Long = 0L

    // Listening timer — tracks actual playback time (excludes pause/buffer)
    private val _listeningTimeMs = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val listeningTimeMs: kotlinx.coroutines.flow.StateFlow<Long> = _listeningTimeMs
    // Running segment start (0 = not running), exposed so a surface opened mid-session shows the full time (beads_adagio-5p5).
    private val _listeningSegmentStartMs = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val listeningSegmentStartMs: kotlinx.coroutines.flow.StateFlow<Long> = _listeningSegmentStartMs
    private var listeningSegmentStartTime: Long
        get() = _listeningSegmentStartMs.value
        set(value) { _listeningSegmentStartMs.value = value }

    // Time-shift buffer
    private val timeShiftBuffer = TimeShiftBuffer(context.cacheDir, OkHttpClient())
    private var isPlayingBufferedFile = false
    private var timeShiftCaptureJob: Job? = null
    private var liveChannelForCatchUp: Channel? = null

    // Channel debouncing
    private var lastTeardownTime: Long = 0L
    private var pendingPlayJob: Job? = null

    // Connection retry with backoff
    private var retryCount: Int = 0
    private var hasReceivedPlayingEvent: Boolean = false
    private var retryJob: Job? = null
    private var stablePlaybackJob: Job? = null
    private companion object {
        const val MAX_RETRIES = 3
        const val DEBOUNCE_WINDOW_MS = 10_000L
        const val DEBOUNCE_DELAY_MS = 1_500L
        // Reset retry budget after this much continuous playback so a long
        // listening session that hits one network swap gets a full retry budget.
        const val STABLE_PLAYBACK_RESET_MS = 30_000L
        val START_EVENTS = setOf(MediaPlayer.Event.Opening, MediaPlayer.Event.Buffering, MediaPlayer.Event.Playing)
    }

    // Network change monitoring — triggers immediate reconnect on wifi↔mobile swap
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private lateinit var networkCallback: ConnectivityManager.NetworkCallback

    // Audio focus
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // Pending resume after a TRANSIENT focus loss + duck state (beads_adagio-ir7.1).
    // Capture is cleared by user pause/stop, permanent loss and every play* entry.
    private val focus = FocusResumeState()
    // Last on-demand URL/start opened — needed to re-open after a long interruption
    // (or a loss that hit while the stream was still opening).
    private var onDemandStreamUrl: String? = null
    private var onDemandStartPositionMs: Long = 0L

    /** Last requested audiobook rate (open or setRate); re-used when Retry re-opens. */
    private var onDemandRate: Float = 1.0f
    private val audioFocusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setOnAudioFocusChangeListener { focusChange ->
            scope.launch { handleAudioFocusChange(focusChange) }
        }
        .build()

    init {
        attachEventListener()
        setupCastCallbacks()
        networkCallback = registerReconnectOnNetwork(connectivityManager) { scope.launch { handleNetworkAvailable() } }
    }

    private fun handleNetworkAvailable() {
        val channel = _currentChannel.value ?: return
        if (!PlaybackContract.shouldReconnectOnNetwork(_playbackState.value, isSwitchingChannels, castManager.isCasting.value)) return
        DebugLogger.log("Network available — auto-reconnecting ${channel.name}", DebugLogger.Category.PLAYER)
        retryCount = 0
        retryJob?.cancel()
        doPlay(channel)
    }

    private fun setupCastCallbacks() {
        castManager.onCastSessionStarted = {
            try {
                // Transfer current local playback to Cast
                val channel = _currentChannel.value
                if (channel != null && _playbackState.value !is PlaybackState.Idle) {
                    DebugLogger.log("Cast connected — transferring ${channel.name} to Cast", DebugLogger.Category.PLAYER)
                    // Stop local VLC playback but keep current channel
                    isSwitchingChannels = true
                    // The stop runs on vlc-player, outside this try: log a failure there
                    // instead of crashing, as before ir7.17 — Cast takes over regardless.
                    stopPlayer(rethrow = false)
                    stopBitratePolling()
                    accumulateListeningSegment()
                    audioManager.abandonAudioFocusRequest(audioFocusRequest)
                    dropFocusCapture()
                    focus.reset()
                    // Send to Cast
                    castManager.loadMedia(channel, liveStreamUrl(channel))
                }
            } catch (e: Exception) {
                DebugLogger.log("Cast session transfer error — ${e.message}", DebugLogger.Category.PLAYER)
            }
        }
        castManager.onCastSessionEnded = {
            try {
                // Resume local playback if we had a channel
                val channel = _currentChannel.value
                if (channel != null) {
                    DebugLogger.log("Cast disconnected — resuming ${channel.name} locally", DebugLogger.Category.PLAYER)
                    doPlay(channel)
                }
            } catch (e: Exception) {
                DebugLogger.log("Cast session resume error — ${e.message}", DebugLogger.Category.PLAYER)
            }
        }

        // Observe remote playback state to keep _playbackState in sync
        scope.launch {
            castManager.remotePlaybackState.collect { remoteState ->
                if (castManager.isCasting.value) {
                    _playbackState.value = remoteState
                    when (remoteState) {
                        is PlaybackState.Playing -> {
                            if (listeningSegmentStartTime == 0L) {
                                listeningSegmentStartTime = System.currentTimeMillis()
                            }
                        }
                        is PlaybackState.Paused, is PlaybackState.Idle, is PlaybackState.Error -> {
                            accumulateListeningSegment()
                        }
                        else -> {}
                    }
                }
            }
        }
    }

    private fun buildLibVLC(): LibVLC {
        val cachingMs = (bufferDurationSeconds * 1000).toString()
        DebugLogger.log("Building LibVLC with caching=${cachingMs}ms (${bufferDurationSeconds}s)", DebugLogger.Category.VLC)
        // VlcFactory appends --no-video --no-spu. No --aout: libVLC 3.x has no aaudio
        // module, and libvlcjni picks opensles/audiotrack per device when none is forced.
        return VlcFactory.libVLC(
            context,
            listOf("--clock-synchro=0", "--no-audio-time-stretch"),
        )
    }

    private fun attachEventListener() {
        mediaPlayer.setEventListener { event ->
            scope.launch {
                handleEvent(event)
            }
        }
    }

    private fun handleEvent(event: MediaPlayer.Event) {
        // ir7.17: anything emitted before the latest stop finished is from superseded
        // media (a switch, stop, capture or rebuild already set state on Main).
        if (gens.isStale) return
        // S-1: an opening-state capture stopped the player; start events still
        // queued from before the stop must not overwrite Paused.
        if (focus.holdsStoppedPlayer && event.type in START_EVENTS) return
        when (event.type) {
            MediaPlayer.Event.Opening -> {
                isSwitchingChannels = false
                DebugLogger.log("Opening stream for ${_currentChannel.value?.name}", DebugLogger.Category.VLC)
                _playbackState.value = PlaybackState.Buffering
            }
            MediaPlayer.Event.Buffering -> {
                val pct = event.buffering
                DebugLogger.log("Buffering ${pct}%", DebugLogger.Category.VLC)
                // Only show Buffering UI before the first Playing event.
                // Once playing, ignore sub-100% micro-buffer fluctuations.
                if (pct < 100f && _playbackState.value !is PlaybackState.Playing) {
                    _playbackState.value = PlaybackState.Buffering
                }
            }
            MediaPlayer.Event.Playing -> {
                DebugLogger.log("Playing ${_currentChannel.value?.name}", DebugLogger.Category.VLC)
                hasReceivedPlayingEvent = true
                retryJob?.cancel()
                _playbackState.value = if (isPlayingBufferedFile) PlaybackState.CatchingUp else PlaybackState.Playing
                startBitratePolling()
                listeningSegmentStartTime = System.currentTimeMillis()
                // Reset retry budget only after sustained playback — protects against
                // a flaky stream that briefly connects between failures.
                stablePlaybackJob?.cancel()
                stablePlaybackJob = scope.launch {
                    delay(STABLE_PLAYBACK_RESET_MS)
                    val s = _playbackState.value
                    if (s is PlaybackState.Playing || s is PlaybackState.CatchingUp) {
                        retryCount = 0
                    }
                }
            }
            MediaPlayer.Event.Paused -> {
                DebugLogger.log("Paused", DebugLogger.Category.VLC)
                _playbackState.value = PlaybackState.Paused
                stopBitratePolling()
                accumulateListeningSegment()
            }
            // libVLC 3.x (ir7.17): Stopped only follows our own stop(), so it always
            // arrives while stale and is dropped above; natural ends send EndReached /
            // EncounteredError. The terminal mapping is kept for safety, not expected to fire.
            MediaPlayer.Event.Stopped -> {
                DebugLogger.log("Stopped", DebugLogger.Category.VLC)
                stopBitratePolling()
                accumulateListeningSegment()
                when (terminalAction(TerminalEvent.Stopped)) {
                    TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                    TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                    TerminalAction.RetryZeroBytes -> retryOrFail("Stream ended", ZERO_BYTES_MESSAGE)
                    TerminalAction.Default, TerminalAction.PlaySubItem, null -> Unit
                }
            }
            MediaPlayer.Event.EndReached -> when (terminalAction(TerminalEvent.EndReached)) {
                TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                // Radio 0 bytes (e.g. Icecast at its listener cap). The guard has
                // already excluded switching and the time-shift buffer.
                TerminalAction.RetryZeroBytes -> retryOrFail("Stream ended", ZERO_BYTES_MESSAGE)
                TerminalAction.PlaySubItem -> playFirstSubItem()
                TerminalAction.Default -> handleEndReached()
                null -> Unit
            }
            MediaPlayer.Event.EncounteredError -> when (terminalAction(TerminalEvent.Error)) {
                // On-demand errors used to be dropped silently (channel-gated below).
                TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                null -> Unit
                else -> if (!isSwitchingChannels && _currentChannel.value != null) retryOrFail(PLAYBACK_ERROR_MESSAGE)
            }
        }
    }

    /**
     * Never-played / 0-byte decision for a terminal event (beads_adagio-ir7.2),
     * gated by [PlaybackContract.terminalGuard]. A user stop() clears the source
     * first, so it reaches the contract as null → Default.
     * null = already handled, ignore.
     */
    private fun terminalAction(event: TerminalEvent): TerminalAction? {
        val media = mediaPlayer.media // getMedia() retains; released below
        when (PlaybackContract.terminalGuard(
            retryPending = retryJob?.isActive == true,
            isError = _playbackState.value is PlaybackState.Error,
            switching = isSwitchingChannels,
            captured = focus.capture != null,
            bufferedFile = isPlayingBufferedFile,
            hasMedia = media != null,
        )) {
            TerminalGuard.Ignore -> return null.also { media?.release() }
            TerminalGuard.Default -> return TerminalAction.Default.also { media?.release() }
            TerminalGuard.Evaluate -> Unit
        }
        val subItems = media!!.subItems().let { try { it.count } finally { it.release() } }
        val stats = media.stats.also { media.release() }
        val timeMs = playerTimeMs()
        // libVLC 3.x stats are 32-bit ints: read unsigned so a >2 GiB stream never goes negative.
        val readBytes = stats?.readBytes?.toUInt()?.toLong() ?: 0L
        val playedAbuffers = stats?.playedAbuffers?.toUInt()?.toLong() ?: 0L
        val action = PlaybackContract.terminalEventAction(
            _playbackSource.value, event,
            readBytes = readBytes,
            playedAbuffers = playedAbuffers,
            timeMs = timeMs,
            subItems = subItems,
            expansions = playlistExpansions,
        )
        if (action != TerminalAction.Default) {
            DebugLogger.log("$event → $action (readBytes=$readBytes, playedAbuffers=$playedAbuffers, time=$timeMs, subItems=$subItems, expansions=$playlistExpansions)", DebugLogger.Category.VLC)
        }
        return action
    }

    /**
     * The ended media was a playlist (remote .m3u/.pls) that libVLC 3.x parsed into
     * sub-items without playing any (te9): play its first entry on the same player,
     * as the VLC app does. Only the entry's URI is used: the sub-item itself carries the
     * playlist's `#EXTVLCOPT:` options, and libVLC applies the ones it marks safe, which
     * include `sub-file` (opens any local path; beads_adagio-dr2). A fresh Media gets the
     * app's options only.
     * Retry/network-reconnect re-open the channel URL, re-fetching the playlist.
     * ponytail: first entry only; trying the next mirror on failure would need a queue.
     */
    private fun playFirstSubItem() {
        val parent = mediaPlayer.media ?: return fail(NEVER_PLAYED_MESSAGE) // getMedia() retains
        val uri = try {
            parent.subItems().let { subs ->
                try {
                    if (subs.count > 0) subs.getMediaAt(0).let { try { it.uri } finally { it.release() } } else null
                } finally {
                    subs.release()
                }
            }
        } finally {
            parent.release()
        }?.toString() ?: return fail(NEVER_PLAYED_MESSAGE)
        if (!PlaybackContract.isPlayableSubItemUri(uri)) {
            DebugLogger.log("Playlist entry rejected (not a stream scheme): ${UrlSanitizer.redact(uri)}", DebugLogger.Category.VLC)
            return fail(NEVER_PLAYED_MESSAGE)
        }
        playlistExpansions++
        resolvedStreamUrl = (_playbackSource.value as? PlaybackSource.Radio)?.let { it.channel.streamURL to uri }
        DebugLogger.log("Playlist expanded — playing its first entry ${UrlSanitizer.redact(uri)}", DebugLogger.Category.VLC)
        val sub = Media(libVLC, Uri.parse(uri))
        if (_playbackSource.value is PlaybackSource.Radio) applyLiveOptions(sub) else applyOnDemandOptions(sub)
        isSwitchingChannels = true // the ended parent's stop is ours, not a failure
        openMedia(stopPlayer(), sub)
    }

    private fun liveStreamUrl(channel: Channel) = PlaybackContract.liveStreamUrl(channel.streamURL, resolvedStreamUrl?.first, resolvedStreamUrl?.second)

    /** Per-media options for a live stream ([doPlay] and its playlist entries). */
    private fun applyLiveOptions(media: IMedia) {
        val cachingMs = (bufferDurationSeconds * 1000).toString()
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=$cachingMs")
        media.addOption(":live-caching=$cachingMs")
        media.addOption(":no-video")
    }

    private fun applyOnDemandOptions(media: IMedia) {
        media.setHWDecoderEnabled(true, false)
        media.addOption(":no-video")
    }

    /** On-demand failure: halt, tell the user, never auto-advance. */
    private fun fail(message: String) {
        stopBitratePolling()
        // Mid-track error: Retry re-opens at onDemandStartPositionMs, so keep our place.
        onDemandStartPositionMs = failurePositionMs(hasReceivedPlayingEvent, playerTimeMs(), onDemandStartPositionMs)
        // S-A: un-played again, so currentPositionMs() reports the failure point
        // (not the dead player's -1 -> 0) to library save / audiobook sync.
        hasReceivedPlayingEvent = false
        _playbackState.value = PlaybackState.Error(message)
    }

    /** Live retry within the existing budget, else a terminal error. */
    private fun retryOrFail(reason: String, exhaustedMessage: String = reason) {
        if (retryCount < MAX_RETRIES) {
            retryConnection(reason)
        } else {
            DebugLogger.log("$reason for ${_currentChannel.value?.name} (retries exhausted)", DebugLogger.Category.VLC)
            _playbackState.value = PlaybackState.Error(exhaustedMessage)
            stopBitratePolling()
        }
    }

    private fun handleEndReached() {
        when (PlaybackContract.endReachedPolicy(_playbackSource.value)) {
            // On-demand content finished — library tracks auto-advance the
            // queue (baw.3.2); audiobook files chain the book's next file
            // via the coordinator (beads_adagio-59p.1.5).
            EndReachedPolicy.AutoAdvance -> {
                // A pending focus capture means we paused it — the item can't
                // have legitimately finished (server closed the paused stream).
                if (!isSwitchingChannels && focus.capture == null) {
                    DebugLogger.log("EndReached — on-demand item ended, auto-advancing", DebugLogger.Category.VLC)
                    when (_playbackSource.value) {
                        is PlaybackSource.Audiobook -> onAudiobookFileEnded?.invoke()
                        else -> onLibraryTrackEnded?.invoke()
                    }
                }
            }
            // Live radio (or no source): unchanged behaviour — a live stream
            // should never legitimately end, so treat EndReached as transient.
            EndReachedPolicy.RetryAsError -> {
                // Ignore stale events from channel switches or user-initiated stop
                if (!isSwitchingChannels && _currentChannel.value != null) {
                    // When buffer playback ends, go back to live
                    if (isPlayingBufferedFile) {
                        DebugLogger.log("TimeShift: buffer playback ended, returning to live", DebugLogger.Category.TIMESHIFT)
                        isPlayingBufferedFile = false
                        val liveChannel = liveChannelForCatchUp
                        liveChannelForCatchUp = null
                        if (liveChannel != null) {
                            _timeShiftMs.value = 0L
                            doPlay(liveChannel)
                        }
                    } else {
                        // Live streams shouldn't legitimately end — treat as a transient
                        // failure (typical cause: network swap, e.g. wifi → mobile).
                        retryOrFail("Stream ended")
                    }
                }
            }
        }
    }

    private fun startBitratePolling() {
        bitrateJob?.cancel()
        bitrateJob = scope.launch {
            var lastReadBytes: Long = -1L
            var lastTimestamp: Long = 0L
            while (true) {
                delay(5_000L)
                val media = mediaPlayer.media ?: continue // getMedia() retains; release on every path
                val stats = try { media.stats } finally { media.release() } ?: continue
                val now = System.currentTimeMillis()
                // 32-bit counter in libVLC 3.x: a wrap gives a negative delta, which the peak check ignores.
                val readBytes = stats.readBytes.toUInt().toLong()
                if (lastReadBytes >= 0 && lastTimestamp > 0) {
                    val elapsedMs = now - lastTimestamp
                    if (elapsedMs > 0) {
                        val bytesPerSec = (readBytes - lastReadBytes) * 1000f / elapsedMs
                        val currentKbps = bytesPerSec * 8f / 1000f
                        if (currentKbps > peakBitrateKbps) {
                            peakBitrateKbps = currentKbps
                        }
                        _bitrateKbps.value = peakBitrateKbps
                    }
                }
                lastReadBytes = readBytes
                lastTimestamp = now
            }
        }
    }

    private fun stopBitratePolling() {
        bitrateJob?.cancel()
        bitrateJob = null
    }

    fun updateBufferDuration(seconds: Int) {
        val clamped = seconds.coerceIn(5, 15)
        if (clamped == bufferDurationSeconds) return
        bufferDurationSeconds = clamped

        // Rebuild LibVLC + MediaPlayer with new caching values
        val wasPlaying = _currentChannel.value != null && _playbackState.value is PlaybackState.Playing
        val currentCh = _currentChannel.value

        stopBitratePolling()
        val oldPlayer = mediaPlayer
        val oldLib = libVLC
        oldPlayer.setEventListener(null)
        stopPlayer { oldPlayer.release(); oldLib.release() } // Main only ever sees the new player

        libVLC = buildLibVLC()
        mediaPlayer = VlcFactory.mediaPlayer(libVLC)
        attachEventListener()

        // Resume playback if we were playing
        if (wasPlaying && currentCh != null) {
            play(currentCh)
        }
    }

    fun setChannelList(channels: List<Channel>) {
        channelList = channels
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                DebugLogger.log("Audio focus gained", DebugLogger.Category.AUDIO)
                // Un-duck AND resume: a duck can be followed by a transient loss.
                val gain = focus.onGain(_playbackSource.value, restartAfterMs())
                if (gain.restoreVolume) command { it.setVolume(100) }
                gain.plan?.let(::applyFocusResumePlan)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                DebugLogger.log("Audio focus lost permanently", DebugLogger.Category.AUDIO)
                focus.reset()
                timeShiftCaptureJob?.cancel()
                timeShiftBuffer.stopCapture()
                stop()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                DebugLogger.log("Audio focus lost transiently", DebugLogger.Category.AUDIO)
                val source = _playbackSource.value
                val playing = playerIsPlaying()
                val opening = isOpeningOnDemand(source, _playbackState.value, playing, hasReceivedPlayingEvent)
                if (source != null && (playing || opening)) {
                    val positionMs = currentPositionMs() // pending start while opening
                    val rate = onDemandRate
                    pause() // before capturing: pause() drops any pending capture
                    if (opening) {
                        isSwitchingChannels = true // ignore the stop's stale events
                        stopPlayer()
                        _playbackState.value = PlaybackState.Paused
                    }
                    focus.capture(source, onDemandStreamUrl, positionMs, rate, playerStopped = opening)
                    val channel = _currentChannel.value
                    if (channel != null) {
                        timeShiftCaptureJob = scope.launch {
                            timeShiftBuffer.startCapture(channel, liveStreamUrl(channel))
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                DebugLogger.log("Audio focus ducking", DebugLogger.Category.AUDIO)
                if (playerIsPlaying()) {
                    focus.duck()
                    command { it.setVolume(40) }
                }
            }
        }
    }

    // Restart threshold = the buffer duration the app configures as VLC
    // :network-caching (doPlay), matching iOS lir's bufferDuration. ponytail: on-demand
    // media don't get that option (libVLC default applies), so this is a server-idle
    // heuristic, not a measured connection timeout.
    private fun restartAfterMs(): Long = bufferDurationSeconds * 1000L

    /** Applies a focus-resume plan: resume in place, restart, or drop if stale. */
    private fun applyFocusResumePlan(plan: FocusResumePlan) {
        when (plan) {
            FocusResumePlan.Drop -> {
                DebugLogger.log("Focus resume: capture is stale, dropping", DebugLogger.Category.AUDIO)
                dropFocusCapture()
            }
            FocusResumePlan.ResumeRadio -> {
                val bufferFile = timeShiftBuffer.stopCapture()
                timeShiftCaptureJob?.cancel()
                if (bufferFile != null && bufferFile.length() > 0) {
                    liveChannelForCatchUp = _currentChannel.value
                    playBufferedFile(bufferFile)
                } else {
                    resume()
                }
            }
            FocusResumePlan.ResumeInPlace -> {
                DebugLogger.log("Focus resume: short interruption, resuming in place", DebugLogger.Category.AUDIO)
                resume()
            }
            is FocusResumePlan.Restart -> reopenOnDemand(plan.source, plan.positionMs, plan.rate)
        }
    }

    /** Re-opens the loaded on-demand item at [positionMs] (focus restart, or play after a stopped open). */
    private fun reopenOnDemand(source: PlaybackSource?, positionMs: Long, rate: Float) {
        val url = onDemandStreamUrl ?: return dropFocusCapture()
        DebugLogger.log("Re-opening on-demand item at ${positionMs}ms", DebugLogger.Category.AUDIO)
        when (source) {
            is PlaybackSource.Library -> playLibraryTrack(url, source, positionMs)
            is PlaybackSource.Audiobook -> playAudiobookFile(url, source, positionMs, rate)
            is PlaybackSource.Radio, null -> Unit // unreachable: radio plans ResumeRadio
        }
    }

    /** Cancels a pending focus resume and tears down its time-shift capture. */
    private fun dropFocusCapture() {
        focus.cancel()
        timeShiftCaptureJob?.cancel()
        timeShiftBuffer.cleanup()
        isPlayingBufferedFile = false
        liveChannelForCatchUp = null
    }

    private fun playBufferedFile(file: java.io.File) {
        DebugLogger.log("TimeShift: playing buffered file ${file.name}", DebugLogger.Category.TIMESHIFT)
        isPlayingBufferedFile = true
        _playbackState.value = PlaybackState.CatchingUp

        isSwitchingChannels = true
        val gen = stopPlayer()

        val media = Media(libVLC, Uri.parse(file.absolutePath))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":no-video")
        openMedia(gen, media)
    }

    fun play(channel: Channel) {
        DebugLogger.log("play(): channel=${channel.name}, buffer=${bufferDurationSeconds}s, url=${UrlSanitizer.redact(channel.streamURL)}", DebugLogger.Category.PLAYER)

        // Cancel any pending debounced play
        pendingPlayJob?.cancel()
        dropFocusCapture()
        focus.releaseSleepHold()

        // Reset retry state for new channel
        retryCount = 0
        hasReceivedPlayingEvent = false
        retryJob?.cancel()

        // Debounce rapid channel switches (e.g. repeated next/prev presses)
        val isAlreadyPlaying = _currentChannel.value != null
        val timeSinceTeardown = System.currentTimeMillis() - lastTeardownTime
        val shouldDebounce = isAlreadyPlaying || (lastTeardownTime > 0 && timeSinceTeardown < DEBOUNCE_WINDOW_MS)
        if (shouldDebounce) {
            DebugLogger.log("Debouncing play for ${channel.name} (alreadyPlaying=$isAlreadyPlaying, timeSinceTeardown=${timeSinceTeardown}ms)", DebugLogger.Category.PLAYER)
            // Guard against stale VLC events during the debounce window —
            // doPlay() will handle the actual stop when the delay expires.
            isSwitchingChannels = true
            _currentChannel.value = channel
            _playbackState.value = PlaybackState.Buffering
            pendingPlayJob = scope.launch {
                delay(DEBOUNCE_DELAY_MS)
                doPlay(channel)
            }
        } else {
            doPlay(channel)
        }
    }

    private fun doPlay(channel: Channel) {
        // Guard against stale VLC events FIRST, before updating channel/state
        isSwitchingChannels = true
        val gen = stopPlayer()
        stopBitratePolling()
        dropFocusCapture()
        onDemandStreamUrl = null
        playlistExpansions = 0
        resolvedStreamUrl = null

        val source = PlaybackSource.Radio(channel)
        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source))
        _currentChannel.value = channel
        _playbackSource.value = source
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()
        _timeShiftMs.value = 0L
        pausedAtSystemTime = 0L

        ContextCompat.startForegroundService(
            context, Intent(context, AudioPlaybackService::class.java)
        )

        if (castManager.isCasting.value) {
            DebugLogger.log("doPlay(): casting ${channel.name} to Cast device", DebugLogger.Category.PLAYER)
            // Casting from the start: VLC never opens the playlist, so the receiver gets the
            // channel URL as before (ponytail: a .pls/.m3u station won't play on Cast until
            // it was played locally first; resolving it here would need our own fetch+parse).
            castManager.loadMedia(channel, liveStreamUrl(channel))
            return
        }

        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Play blocked — audio focus denied (another app has focus)", DebugLogger.Category.AUDIO)
            _playbackState.value = PlaybackState.Idle
            return
        }

        val media = Media(libVLC, Uri.parse(channel.streamURL))
        applyLiveOptions(media)
        openMedia(gen, media)
    }

    /**
     * Plays a Navidrome library track from [streamUrl] (baw.3.2).
     *
     * Mirrors [doPlay] but for on-demand content: it switches the player out of
     * radio mode (clears [currentChannel], so the live auto-reconnect / retry
     * paths stay dormant) and sets [playbackSource] to [source]. From that point
     * [PlaybackContract] routes EndReached to auto-advance and reports the track as
     * seekable with a real duration. The canonical queue/index live in
     * [MusicQueueManager]; this only renders the audio for the active track.
     *
     * [startPositionMs] (baw.10 resume-at-position) is applied via a VLC
     * `:start-time=` media option BEFORE `mediaPlayer.play()` — the demuxer
     * seeks during Opening, so no audio ever renders from position 0 and
     * baw.11's iOS-style mute-during-seek workaround has no window to hide.
     * This assumes the stream is seekable at open (local file or
     * byte-range-servable HTTP — the same assumption [seekToPositionMs] makes
     * for the scrubber); behavior against a forced-transcode Subsonic stream
     * is unverified (tracked as baw.15).
     */
    override fun playLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long) {
        DebugLogger.log(
            "playLibraryTrack(): track=${source.currentTrack.title}, index=${source.index}/${source.queue.size}, startPositionMs=$startPositionMs",
            DebugLogger.Category.PLAYER,
        )
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        retryCount = 0
        hasReceivedPlayingEvent = false

        // Guard against stale VLC events FIRST, before updating state.
        isSwitchingChannels = true
        val gen = stopPlayer()
        stopBitratePolling()
        dropFocusCapture()
        focus.releaseSleepHold()
        onDemandStreamUrl = streamUrl
        onDemandStartPositionMs = startPositionMs
        playlistExpansions = 0
        resolvedStreamUrl = null

        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source))
        // Library, not radio: clear the channel so live-only logic (network
        // reconnect, EndReached-as-error, XM polling) stays dormant.
        _currentChannel.value = null
        _playbackSource.value = source
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()
        _timeShiftMs.value = 0L
        pausedAtSystemTime = 0L

        ContextCompat.startForegroundService(
            context, Intent(context, AudioPlaybackService::class.java)
        )

        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Library play blocked — audio focus denied", DebugLogger.Category.AUDIO)
            _playbackState.value = PlaybackState.Idle
            return
        }

        val media = Media(libVLC, Uri.parse(streamUrl))
        applyOnDemandOptions(media)
        if (startPositionMs > 0) {
            media.addOption(":start-time=${startPositionMs / 1000.0}")
        }
        openMedia(gen, media)
    }

    /**
     * Refreshes the active library snapshot without restarting playback (baw.9.3).
     * Used after a queue reorder so Up Next / Android Auto pick up the new order.
     * No-op when the player is not currently in a library session (radio, or
     * nothing playing) — a stale/late refresh must never override a live source.
     */
    override fun updateLibrarySource(source: PlaybackSource.Library) {
        if (_playbackSource.value !is PlaybackSource.Library) return
        _playbackSource.value = source
    }

    /**
     * Plays ONE audiobook file (beads_adagio-59p.1.5) — mirrors
     * [playLibraryTrack]: clears radio state, sets the source to [source] (so
     * [PlaybackContract] reports seekable/whole-book duration and routes
     * EndReached to [onAudiobookFileEnded]), and opens the file at
     * [startPositionMs] via `:start-time`. [rate] is re-applied after play —
     * libVLC resets the playback rate on every media change.
     */
    override fun playAudiobookFile(
        streamUrl: String,
        source: PlaybackSource.Audiobook,
        startPositionMs: Long,
        rate: Float,
    ) {
        DebugLogger.log(
            "playAudiobookFile(): book=${source.bookTitle}, startPositionMs=$startPositionMs, rate=$rate",
            DebugLogger.Category.PLAYER,
        )
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        retryCount = 0
        hasReceivedPlayingEvent = false

        // Guard against stale VLC events FIRST, before updating state.
        isSwitchingChannels = true
        val gen = stopPlayer()
        stopBitratePolling()
        dropFocusCapture()
        // A new load is a play; an auto-advance racing a sleep fire is re-held by
        // the coordinator right after (AudiobookPlaybackCoordinator.loadFileAt).
        focus.releaseSleepHold()
        onDemandStreamUrl = streamUrl
        onDemandStartPositionMs = startPositionMs
        playlistExpansions = 0
        resolvedStreamUrl = null
        onDemandRate = rate

        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source))
        // On-demand, not radio: clear the channel so live-only logic stays dormant.
        _currentChannel.value = null
        _playbackSource.value = source
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()
        _timeShiftMs.value = 0L
        pausedAtSystemTime = 0L

        ContextCompat.startForegroundService(
            context, Intent(context, AudioPlaybackService::class.java)
        )

        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Audiobook play blocked — audio focus denied", DebugLogger.Category.AUDIO)
            _playbackState.value = PlaybackState.Idle
            return
        }

        val media = Media(libVLC, Uri.parse(streamUrl))
        applyOnDemandOptions(media)
        if (startPositionMs > 0) {
            media.addOption(":start-time=${startPositionMs / 1000.0}")
        }
        // libVLC resets the rate on every media change: apply after play().
        openMedia(gen, media) { if (rate != 1.0f) it.rate = rate }
    }

    /** Refreshes audiobook metadata (chapter change) without restarting playback. */
    override fun updateAudiobookSource(source: PlaybackSource.Audiobook) {
        if (_playbackSource.value !is PlaybackSource.Audiobook) return
        _playbackSource.value = source
    }

    /** Applies a playback rate to the active media (audiobook variable speed). */
    override fun setRate(rate: Float) {
        DebugLogger.log("setRate($rate)", DebugLogger.Category.PLAYER)
        onDemandRate = rate
        command { it.rate = rate }
        focus.updateRate(rate)
    }

    /** Current playback position in milliseconds (library scrubber; baw.3.6). */
    override fun currentPositionMs(): Long = reportedPositionMs(
        _playbackSource.value, hasReceivedPlayingEvent, playerTimeMs(),
        pendingStartMs = focus.capture?.positionMs ?: onDemandStartPositionMs,
    )

    /**
     * Seeks the active library track to [positionMs], clamped into the track's
     * known duration (baw.3.6). Live radio never calls this — it is non-seekable
     * per [PlaybackContract].
     */
    override fun seekToPositionMs(positionMs: Long) {
        val durationMs = playerLengthMs() // -1 when unknown
        val target = clampSeekMs(positionMs, durationMs)
        DebugLogger.log("seekToPositionMs(): requested=$positionMs, clamped=$target, len=$durationMs", DebugLogger.Category.PLAYER)
        command { it.time = target }
        focus.updatePosition(target)
        // Not yet playing (opening, or stopped by an opening capture): the seek
        // is the new pending start — reported position and any re-open honour it.
        if (!hasReceivedPlayingEvent) onDemandStartPositionMs = target
    }

    private fun retryConnection(reason: String) {
        retryCount++
        val delayMs = (retryCount * 1500L)
        DebugLogger.log("Retry $retryCount/$MAX_RETRIES ($reason) in ${delayMs}ms", DebugLogger.Category.PLAYER)
        _playbackState.value = PlaybackState.Buffering
        retryJob = scope.launch {
            delay(delayMs)
            val channel = _currentChannel.value ?: return@launch
            doPlay(channel)
        }
    }

    fun pause() {
        // A user pause during an interruption cancels the pending resume.
        if (focus.capture != null) dropFocusCapture()
        if (PlaybackContract.castOwnsTransport(castManager.isCasting.value, _currentChannel.value != null)) {
            accumulateListeningSegment()
            castManager.pause()
            return
        }
        if (playerIsPlaying()) {
            pausedAtSystemTime = System.currentTimeMillis()
            accumulateListeningSegment()
            command { it.pause() }
        }
    }

    /**
     * ir7.15.4 sleep timer: the coordinator ticks on IO; [pause] owns Main-thread
     * state. Re-checks the source when the post runs (review L3) — music/radio may
     * have taken the player since. A no-op pause (file still opening) is retried
     * by the coordinator on its next Playing tick.
     *
     * Review L-a: the coordinator can't tell this pause's Paused from a focus
     * loss's, so the wrapper holds the intent — a transient loss racing this
     * pause (still queued on vlc-player, or a no-op on an opening file) must not
     * resume on regain. Released only by [resume] and the play* entries.
     * Order matters: [pause] -> dropFocusCapture() discards a capture taken by a
     * focus loss that beat this post, so pause() must run before holdForSleep().
     */
    override fun pauseAudiobook(libraryItemId: String) {
        mainHandler.post {
            if (PlaybackContract.sleepPauseApplies(_playbackSource.value, libraryItemId)) {
                pause()
                focus.holdForSleep()
            }
        }
    }

    fun resume() {
        focus.releaseSleepHold() // explicit user play from any surface (UI, session, notification, Auto)
        val channel = _currentChannel.value
        val route = PlaybackContract.resumeRoute(
            _playbackState.value, _playbackSource.value, castManager.isCasting.value,
            hasChannel = channel != null, hasFocusCapture = focus.capture != null,
            hasReceivedPlayingEvent = hasReceivedPlayingEvent,
        )
        if (route == ResumeRoute.CastPlay) {
            listeningSegmentStartTime = System.currentTimeMillis()
            castManager.play()
            return
        }
        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Resume blocked — audio focus denied (another app has focus)", DebugLogger.Category.AUDIO)
            return
        }
        when (route) {
            // User play during an interruption: same restore as a focus regain, so
            // a dead paused on-demand stream is re-opened instead of auto-advancing.
            ResumeRoute.FocusPlan ->
                focus.take(_playbackSource.value, restartAfterMs())?.let(::applyFocusResumePlan)
            // N-1: opening capture cancelled by a user pause left the player stopped.
            // S-B: Error/Idle on-demand — re-open at the failure point, not the dead media's :start-time.
            ResumeRoute.Reopen -> reopenOnDemand(_playbackSource.value, onDemandStartPositionMs, onDemandRate)
            ResumeRoute.PlayChannel -> channel?.let { play(it) }
            ResumeRoute.CastPlay, ResumeRoute.ResumeLocal -> resumeLocal()
        }
    }

    private fun resumeLocal() {
        listeningSegmentStartTime = System.currentTimeMillis()
        if (pausedAtSystemTime > 0L) {
            _timeShiftMs.value = PlaybackContract.timeShiftAfterResume(
                _playbackSource.value, _timeShiftMs.value, pausedAtSystemTime, System.currentTimeMillis(),
            )
            pausedAtSystemTime = 0L
            DebugLogger.log("Resuming with time-shift: ${_timeShiftMs.value}ms behind live", DebugLogger.Category.TIMESHIFT)
        }
        command { it.play() }
    }

    fun seekToLive() {
        val channel = _currentChannel.value ?: return
        DebugLogger.log("seekToLive(): restarting stream at live edge", DebugLogger.Category.TIMESHIFT)
        _timeShiftMs.value = 0L
        pausedAtSystemTime = 0L
        play(channel)
    }

    fun togglePlayPause() {
        val source = _playbackSource.value
        when (PlaybackContract.toggleAction(_playbackState.value, source)) {
            ToggleAction.Pause -> pause()
            ToggleAction.Resume -> resume()
            ToggleAction.PlayChannel -> _currentChannel.value?.let { play(it) }
            // Library/audiobook Error (Retry button) or Idle: resume() re-opens (S-B).
            ToggleAction.ReopenOnDemand -> resume()
        }
    }

    override fun stop() {
        DebugLogger.log("stop(): channel=${_currentChannel.value?.name}", DebugLogger.Category.PLAYER)
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        stablePlaybackJob?.cancel()
        timeShiftCaptureJob?.cancel()
        timeShiftBuffer.cleanup()
        isPlayingBufferedFile = false
        liveChannelForCatchUp = null
        retryCount = 0
        hasReceivedPlayingEvent = false
        lastTeardownTime = System.currentTimeMillis()
        _currentChannel.value = null  // Clear before stop so async events are ignored
        _playbackSource.value = null
        if (castManager.isCasting.value) {
            castManager.stop()
        }
        stopPlayer()
        stopBitratePolling()
        _playbackState.value = PlaybackState.Idle
        _bitrateKbps.value = 0f
        _streamStartedAt.value = null
        _timeShiftMs.value = 0L
        pausedAtSystemTime = 0L
        _listeningTimeMs.value = 0L
        listeningSegmentStartTime = 0L
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        focus.reset()
    }

    fun playNext() {
        val current = _currentChannel.value ?: return
        val index = channelList.indexOfFirst { it.id == current.id }
        DebugLogger.log("playNext(): current=${current.name}, index=$index, listSize=${channelList.size}", DebugLogger.Category.PLAYER)
        if (index >= 0 && index < channelList.size - 1) {
            play(channelList[index + 1])
        }
    }

    fun playPrevious() {
        val current = _currentChannel.value ?: return
        val index = channelList.indexOfFirst { it.id == current.id }
        DebugLogger.log("playPrevious(): current=${current.name}, index=$index, listSize=${channelList.size}", DebugLogger.Category.PLAYER)
        if (index > 0) {
            play(channelList[index - 1])
        }
    }

    fun prepareFromMediaId(channel: Channel) {
        setChannelList(listOf(channel))
        play(channel)
    }

    /**
     * te9 test hook: attaches a vout to [surface] (null detaches) on the player thread,
     * queued like any command, and waits for it, so an instrumented test can see video decode.
     */
    @VisibleForTesting
    internal fun attachTestVout(surface: SurfaceTexture?) {
        val done = CountDownLatch(1)
        command { player ->
            try {
                if (surface == null) {
                    player.vlcVout.detachViews()
                } else {
                    player.vlcVout.setVideoSurface(surface)
                    player.vlcVout.setWindowSize(64, 48)
                    player.vlcVout.attachViews()
                }
            } finally {
                done.countDown()
            }
        }
        check(done.await(10, TimeUnit.SECONDS)) { "vout command timed out" }
    }

    /** te9 test hook: the current media's stats (a non-blocking read, as bitrate polling does). */
    @VisibleForTesting
    internal fun testMediaStats(): IMedia.Stats? = mediaPlayer.media?.let { try { it.stats } finally { it.release() } }

    /** dr2 test hook: SPU tracks on the current input (non-zero iff a subtitle file was opened). */
    // Runs on the test thread, racy by design, polled by tests: never copy this into production.
    @VisibleForTesting
    internal fun testSpuTracksCount(): Int = if (gens.isStale) 0 else mediaPlayer.spuTracksCount

    /** Whether the VLC player is currently playing audio. */
    val isPlaying: Boolean get() = playerIsPlaying()

    /** ir7.17: see [VlcPlayerThread.stop]. Returns the generation for [openMedia]. */
    private fun stopPlayer(rethrow: Boolean = true, afterStop: () -> Unit = {}): Int =
        playerThread.stop(mediaPlayer, rethrow, afterStop)

    /** ir7.17: see [VlcPlayerThread.open]. */
    private fun openMedia(gen: Int, media: IMedia, afterPlay: (MediaPlayer) -> Unit = {}) =
        playerThread.open(mediaPlayer, gen, media, afterPlay)

    /** ir7.17: a non-lifecycle command, queued behind any in-flight stop/open. */
    private fun command(block: (MediaPlayer) -> Unit) {
        val player = mediaPlayer
        playerThread.run("command") { block(player) }
    }

    // While stale a stop may hold the input lock (time/length would block Main), or the
    // player is released; the old media's values are meaningless either way.
    private fun playerTimeMs(): Long = if (gens.isStale) -1L else mediaPlayer.time
    private fun playerLengthMs(): Long = if (gens.isStale) -1L else mediaPlayer.length
    private fun playerIsPlaying(): Boolean = !gens.isStale && mediaPlayer.isPlaying

    /** Zeroes the session timer, or folds the running segment in and keeps counting (beads_adagio-5p5). */
    private fun startListeningSession(reset: Boolean) {
        if (reset) {
            _listeningTimeMs.value = 0L
            listeningSegmentStartTime = 0L
        } else {
            accumulateListeningSegment()
        }
    }

    private fun accumulateListeningSegment() {
        if (listeningSegmentStartTime > 0L) {
            _listeningTimeMs.value += System.currentTimeMillis() - listeningSegmentStartTime
            listeningSegmentStartTime = 0L
        }
    }

    fun release() {
        stopBitratePolling()
        _listeningTimeMs.value = 0L
        listeningSegmentStartTime = 0L
        try { connectivityManager.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        scope.cancel()
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        val player = mediaPlayer
        val lib = libVLC
        player.setEventListener(null)
        // scope is cancelled, so this boundary never lands: stays stale, reads never touch the released player.
        stopPlayer { player.release(); lib.release() }
        playerThread.shutdown()
        _playbackState.value = PlaybackState.Idle
        _bitrateKbps.value = 0f
    }
}

/**
 * Registers the wifi<->mobile reconnect trigger (beads_adagio-ir7.4, port of
 * iOS aqz.5). Kept outside [VLCPlayerWrapper] (which needs native libVLC) so a
 * Robolectric test can capture the registered callback and prove `onAvailable`
 * reaches [onAvailable].
 */
internal fun registerReconnectOnNetwork(
    connectivityManager: ConnectivityManager,
    onAvailable: () -> Unit,
): ConnectivityManager.NetworkCallback {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onAvailable()
    }
    try {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, callback)
    } catch (e: Exception) {
        DebugLogger.log("Failed to register network callback — ${e.message}", DebugLogger.Category.PLAYER)
    }
    return callback
}

/**
 * The "vlc-player" thread (beads_adagio-ir7.17): every MediaPlayer/LibVLC command
 * runs here, in order, so libVLC 3.x's synchronous stop() never blocks Main.
 * Stop/open/shutdown are called from Main only. [toMain] must take the same hops
 * as event delivery, so a stop's boundary lands after that stop's events.
 */
internal class VlcPlayerThread(private val toMain: (() -> Unit) -> Unit) {
    val gens = PlayerGenerations()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "vlc-player") }

    /**
     * Supersedes every earlier request, stops [player] then runs [afterStop] here.
     * Events are stale (dropped) until the boundary posted after the stop lands on Main.
     */
    fun stop(player: MediaPlayer, rethrow: Boolean = true, afterStop: () -> Unit = {}): Int {
        val gen = gens.request()
        run("stop", rethrow) {
            try {
                player.stop()
                afterStop()
            } finally {
                // Even on a throw: a missing boundary would drop every event forever
                // (UI stuck in Buffering).
                toMain { gens.reached(gen) }
            }
        }
        return gen
    }

    /** Opens [media] after [gen]'s stop, unless a newer request superseded it while queued. */
    fun open(player: MediaPlayer, gen: Int, media: IMedia, afterPlay: (MediaPlayer) -> Unit = {}) {
        run("open") {
            if (!gens.isLatest(gen)) return@run media.release() // stale queued open
            player.media = media
            media.release() // MediaPlayer holds its own reference
            player.play()
            afterPlay(player)
        }
    }

    /** Queues [block]; a throw is logged with the submitting stack, then rethrown unless ![rethrow]. */
    fun run(what: String, rethrow: Boolean = true, block: () -> Unit) {
        if (executor.isShutdown) return // no-op after release()
        val caller = Throwable("vlc-player $what submitted from")
        executor.execute {
            try {
                block()
            } catch (t: Throwable) {
                t.addSuppressed(caller)
                DebugLogger.log("vlc-player $what failed: ${DebugLogger.crashStack(t)}", DebugLogger.Category.PLAYER)
                if (rethrow) throw t
            }
        }
    }

    fun shutdown() = executor.shutdown()
}

/**
 * Request generations for the player thread (beads_adagio-ir7.17). Main calls
 * [request] for every stop/open; the player thread opens only [isLatest] requests,
 * so rapid next/stop spam never opens a superseded stream. Events are [isStale]
 * until the latest request's stop boundary is [reached] (Main only).
 */
internal class PlayerGenerations {
    private val latest = AtomicInteger()
    private var pending = 0 // Main only

    fun request(): Int = latest.incrementAndGet().also { pending = it }

    fun isLatest(gen: Int): Boolean = gen == latest.get()

    fun reached(gen: Int) {
        if (gen == pending) pending = 0
    }

    val isStale: Boolean get() = pending != 0
}
