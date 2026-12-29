package com.adagiostream.android.service.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import kotlin.math.abs
import com.adagiostream.android.service.player.StationConnect.Companion.MAX_RETRIES
import com.adagiostream.android.service.player.StationConnect.Companion.REDUCED_BUFFER_SECONDS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class VLCPlayerWrapper(
    private val context: Context,
    initialBufferSeconds: Int = 10,
    val castManager: CastManager,
) : LibraryTrackPlayer, AudiobookFilePlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _pausedMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** Why it is paused, shown where an error would be: a book or episode cut off (parity-gyw). Any new state clears it. */
    val pausedMessage: kotlinx.coroutines.flow.StateFlow<String?> = _pausedMessage

    private val _streamTitle = kotlinx.coroutines.flow.MutableStateFlow<StreamTitle?>(null)
    /**
     * The song the station sends in its stream, as iOS streamTitle (parity-6kw). Followed only while live: behind
     * live it is cleared, and every new station starts without one.
     */
    val streamTitle: kotlinx.coroutines.flow.StateFlow<StreamTitle?> = _streamTitle

    /**
     * The last title this station's stream sent, paused or behind included. Icecast sends one only when the song
     * changes, so back on live (Back to live, resume) it is shown until the next (beads_adagio-oivk, parity-2lq).
     * Dropped with the station: another one, or stop.
     */
    private var lastStreamTitle: StreamTitle? = null

    /** Live again: what the station sent last, unless it has sent something since. */
    private fun showLastStreamTitle() {
        if (_streamTitle.value == null) _streamTitle.value = lastStreamTitle
    }

    // Every write goes through the setter, so any transition out of a playing state
    // (error, retry pending, pause, stop) folds the listening segment in one place (beads_adagio-5p5).
    private val _playbackState = object {
        val flow = kotlinx.coroutines.flow.MutableStateFlow<PlaybackState>(PlaybackState.Idle)
        var value: PlaybackState
            get() = flow.value
            set(v) {
                if (!PlaybackContract.countsListening(v)) listeningTimer.fold()
                _pausedMessage.value = null
                flow.value = v
                sleepRunner.onState(v)
                keepAwakeForCastTimer()
            }
    }
    val playbackState: kotlinx.coroutines.flow.StateFlow<PlaybackState> = _playbackState.flow

    private val _currentChannel = kotlinx.coroutines.flow.MutableStateFlow<Channel?>(null)
    val currentChannel: kotlinx.coroutines.flow.StateFlow<Channel?> = _currentChannel

    // PlaybackSource seam (baw.3.7). Today only Radio is ever assigned — it
    // mirrors _currentChannel during live playback. baw.3.2 will assign Library
    // when a track is played. getState() and the EndReached handler branch on
    // this via PlaybackContract; a null source is treated as live (conservative).
    private val _playbackSource = object {
        val flow = kotlinx.coroutines.flow.MutableStateFlow<PlaybackSource?>(null)
        var value: PlaybackSource?
            get() = flow.value
            set(v) {
                flow.value = v
                sleepRunner.onSource(v)
                if (v != null && v !is PlaybackSource.Radio) lastChannel = null // next after it stops: nothing, as on iOS
            }
    }
    val playbackSource: kotlinx.coroutines.flow.StateFlow<PlaybackSource?> = _playbackSource.flow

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

    /** A pause or stop, also with nothing loaded: what still waits to start by itself is no longer wanted. */
    var onHalt: (outputGone: Boolean) -> Unit = {}

    /** Whether a book or episode is still to come, see [com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator.isOpening]. */
    var isOpeningBook: () -> Boolean = { false }

    /** The listener's play has ended their pause, see [listenerPause]. */
    var onListenerPlay: (() -> Unit)? = null

    /** An address for the loaded book or episode file that works now, or throws why there is none. See [openWithFreshUrl]. */
    var freshAudiobookUrl: (suspend () -> String)? = null

    /** Whether another book or episode the listener chose is being opened: until it plays or fails, the loaded one doesn't start by itself. */
    var isChoiceOpening: () -> Boolean = { false }

    private val _bitrateKbps = kotlinx.coroutines.flow.MutableStateFlow(0f)
    val bitrateKbps: kotlinx.coroutines.flow.StateFlow<Float> = _bitrateKbps

    private val _streamStartedAt = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    val streamStartedAt: kotlinx.coroutines.flow.StateFlow<Long?> = _streamStartedAt

    private val _channelList = kotlinx.coroutines.flow.MutableStateFlow<List<Channel>>(emptyList())
    val channelList: kotlinx.coroutines.flow.StateFlow<List<Channel>> = _channelList

    /** Counts what the listener plays, and stops: not pause and play, nor what the player does by itself. */
    @Volatile
    var listenerChoices = 0
        private set

    /** The listener's or the sleep timer's pause that holds until the next play, 0 without one. Each has its own number. */
    @Volatile
    var listenerPause = 0
        private set
    private var pauses = 0

    /** For what the app starts or pauses by itself, also in the car (parity-t68.14): a book the listener chose still opens. */
    internal fun notChosen(action: () -> Unit) {
        val choices = listenerChoices
        val pause = listenerPause
        val waits = startAfterCall
        action()
        listenerChoices = choices
        listenerPause = pause
        if (!waits) cancelStartAfterCall() // nobody chose it: it may end the wait, never start one (461t)
    }

    var bufferDurationSeconds: Int = initialBufferSeconds
        private set

    private val libVLC: LibVLC = buildLibVLC()
    private val mediaPlayer: MediaPlayer = VlcFactory.mediaPlayer(libVLC)
    private var bitrateJob: Job? = null
    private var peakBitrateKbps: Float = 0f
    private var isSwitchingChannels: Boolean = false
    // Playlist levels expanded this play (te9); reset by every play entry point.
    private var playlistExpansions = 0
    // Entry the last te9 expansion opened, reset with [playlistExpansions] (beads_adagio-4f3):
    // Cast uses it instead of the playlist URL, via [liveStreamUrl]. Bound to the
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
    @VisibleForTesting // tests wait for it to run what is queued: [FakeVlcTest.settlePlayer]
    internal val playerThread = VlcPlayerThread { mainHandler.post { scope.launch { it() } } }
    private val gens = playerThread.gens

    // Listening timer — tracks actual playback time (excludes pause/buffer/error). Monotonic
    // clock so a wall-clock change can't make it jump; surfaces read the same clock (beads_adagio-5p5).
    private val listeningTimer = ListeningTimer(SystemClock::elapsedRealtime)
    val listeningTimeMs: kotlinx.coroutines.flow.StateFlow<Long> = listeningTimer.accumulatedMs
    val listeningSegmentStartMs: kotlinx.coroutines.flow.StateFlow<Long> = listeningTimer.segmentStartMs

    // Sleep timer (beads_adagio-g9y), rules in [SleepTimer]. Here, so that it covers every source and
    // outlives the UI.
    private val sleepRunner: SleepTimerRunner = SleepTimerRunner(
        // The clock delay() runs on: both stop in deep sleep. Playing audio, here or cast, keeps the CPU awake.
        scope, SystemClock::uptimeMillis,
        isAudible = ::isAudible,
        isStopped = { gens.isStale },
        bookPosition = {
            ((_playbackSource.value as? PlaybackSource.Audiobook)?.fileStartSeconds ?: 0.0) + currentPositionMs() / 1000.0
        },
        systemVolume = {
            if (castOwnsTransport) SystemVolume("cast", castManager.deviceVolume())
            else SystemVolume(
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.id },
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble(),
            )
        },
        setVolume = { percent ->
            sleepVolume = percent
            applyVolume()
            // Back to 100 always: whatever ended the fade may have taken the channel away already.
            if (castOwnsTransport || percent == 100) castManager.setStreamVolume(percent / 100.0)
        },
        pause = ::sleepPause,
    )
    val sleepTimer: kotlinx.coroutines.flow.StateFlow<SleepTimer> = sleepRunner.timer
    /** Toasts about the timer; firing has none, the listener is asleep. */
    val sleepTimerEvents: kotlinx.coroutines.flow.SharedFlow<String> = sleepRunner.events
    fun setSleepTimer(option: SleepTimer) {
        sleepRunner.choose(option)
        keepAwakeForCastTimer()
    }
    private var sleepVolume = 100
    /** The timer paused an on-demand item at its very end: the next play is what would have followed. Reset by [stopPlayer]. */
    private var heldAtEnd = false
    private var audibleBuffers = 0
    private var audibleAtMs = 0L
    private val castSleepWakeLock by lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AdagioStream:sleeptimer").apply { setReferenceCounted(false) }
    }

    // Live radio (beads_adagio-6ir), rules in [TimeShiftPolicy]. A station plays on one of two paths:
    //   buffered  [capture] owns the only connection and libVLC reads it through a pipe. A pause pauses
    //             libVLC, which then holds the very next sample, while the capture goes on.
    //   direct    libVLC opens the URL itself; a pause stops it and the next play is live.
    // Main only.
    private class TimeShift {
        /** How long the listener has paused this station: how far behind live. Not capped, see [TimeShiftPolicy.delayMs]. */
        var lagMs = 0L
        /** 0 = playing. */
        var pausedAtMs = 0L
        /** The live moment the listener stopped at: [pausedAtMs] minus the delay then. */
        var heardAtMs = 0L
        var interrupted = false
        /** The paused player is still there, so it can simply continue. */
        var playerHeld = false
        var holdJob: Job? = null
        val isPaused get() = pausedAtMs != 0L
    }

    /** Advanced setting: off = the direct path for all radio. Applies the next time a station starts. */
    var saveAudioWhenPaused = true
    /** This station's connection on the buffered path; null on the direct one. */
    private var capture: TimeShiftBuffer? = null
    /** From the first pause until the listener is live again. Needs a [capture]. */
    private var timeShift: TimeShift? = null
    /** URLs our capture can't play: straight to libVLC for the rest of the session. */
    private val directUrls = mutableSetOf<String>()
    private val timeShiftDir = File(context.cacheDir, "timeshift").apply { deleteRecursively() } // left by a killed process (E10)
    private val timeShiftClient by lazy { OkHttpClient() }
    /** What libVLC sends by default (seen in a request log), so providers can't tell the two paths apart. */
    private val userAgent by lazy {
        val version = LibVLC.version()?.substringBefore(' ') ?: "3.0"
        "VLC/$version LibVLC/$version"
    }
    /** The pipe libVLC is playing. [readEnd] is closed only once libVLC has stopped (see [stopPlayer]). */
    private class Pipe(val readEnd: ParcelFileDescriptor, val isFirst: Boolean) {
        /** When its player started, so from then on the current media is this pipe's. 0 = not yet. */
        var openedAtMs = 0L
        val opened get() = openedAtMs != 0L
        /** Everything there is has been written: the player's end is the stream's, not its own failure. */
        @Volatile var isFinished = false
        /** Where a new player must go on once this one has played out: the stream's timestamps break there. */
        @Volatile var continueAt: Long? = null
    }
    private var pipe: Pipe? = null
    private var silentStartJob: Job? = null
    /** Station being reconnected after its stream dropped while behind: announce when it plays (E4/E5). */
    private var rejoiningChannelId: String? = null
    /** Keeps the capture running with the screen off; while playing, the audio output does that. */
    private val captureWakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AdagioStream:timeshift").apply { setReferenceCounted(false) }
    private val isBehind get() = (timeShift?.lagMs ?: 0L) >= TimeShiftPolicy.MIN_MS

    private val _timeShiftStatus = kotlinx.coroutines.flow.MutableStateFlow<TimeShiftStatus?>(null)
    /** Non-null = behind live, or paused with a usable buffer: show it and the LIVE control. */
    val timeShiftStatus: kotlinx.coroutines.flow.StateFlow<TimeShiftStatus?> = _timeShiftStatus
    private val _timeShiftEvents = kotlinx.coroutines.flow.MutableSharedFlow<TimeShiftEvent>(extraBufferCapacity = 4)
    val timeShiftEvents: kotlinx.coroutines.flow.SharedFlow<TimeShiftEvent> = _timeShiftEvents
    /** Radio is paused but still capturing, or will resume by itself: the service must stay in the foreground. */
    val needsForegroundWhilePaused: Boolean get() =
        timeShift?.isPaused == true || focus.capture?.source is PlaybackSource.Radio || startAfterCall || setAside != null

    // A choice during a call (beads_adagio-461t): selected at once, started when the call is over, silent until then.
    /** The listener chose what is loaded during the call, and has not paused or stopped since. */
    private var startAfterCall = false
    /** The listener pressed Play in the app during this call: it plays anyway, until their pause or stop. */
    private var playsThroughCall = false
    private var callWatch: Job? = null
    /** The station the call interrupted, with its saved audio, while something else is chosen: until that starts. */
    private class SetAside(val channel: Channel, val capture: TimeShiftBuffer, val shift: TimeShift)
    private var setAside: SetAside? = null

    /** The same test as for what starts by itself (#171): ringing, a phone call or a VoIP one. */
    private fun isInCall() = audioManager.mode != AudioManager.MODE_NORMAL

    /** Whether a call holds back what would start now. */
    private fun callHolds() = isInCall() && !playsThroughCall

    private fun cancelStartAfterCall() {
        startAfterCall = false
        if (_pausedMessage.value == STARTS_AFTER_CALL) _pausedMessage.value = null
    }

    // Channel debouncing
    private var lastTeardownTime: Long = 0L
    private var pendingPlayJob: Job? = null

    // Connection retry with backoff, as on iOS (parity-ijd)
    private val connect = StationConnect(SystemClock::elapsedRealtime)
    /** Tests replace the server check. */
    internal var probeServer: suspend (String) -> Int? = { url ->
        StationConnect.headStatus(timeShiftClient, url, userAgent)
    }
    /** After 20 s without data: the station's buffer is [StationConnect.REDUCED_BUFFER_SECONDS] until another is chosen. */
    private var reducedBuffer = false
    private val liveBufferSeconds get() = if (reducedBuffer) minOf(StationConnect.REDUCED_BUFFER_SECONDS, bufferDurationSeconds) else bufferDurationSeconds
    private var hasReceivedPlayingEvent: Boolean = false
    private var retryJob: Job? = null
    private var stablePlaybackJob: Job? = null
    private companion object {
        // libVLC updates its statistics every 250 ms; this long without new audio is a stall.
        const val STALL_MS = 1_500L
        /** Paused longer than this, an HTTP item is opened again: servers commonly drop a stalled reader after 60 s. */
        private const val SERVER_IDLE_MS = 55_000L
        private const val NETWORK_CUT_MS = 30_000L
        /** How long to wait for an address to open a book or episode again. */
        private const val FRESH_URL_LIMIT_MS = 20_000L

        /** How near an earlier cut an end counts as the same place. */
        private const val SAME_PLACE_MS = 2_000L
        private const val CUT_OFF_MESSAGE = "The connection was lost"
        private const val BOOK_CUT_OFF_MESSAGE = "The connection was lost. Press Play to go on from here."
        /** More than a late tick at triple speed can pass a chapter end by. */
        const val FAR_PAST_MS = 10_000L
        const val DEBOUNCE_WINDOW_MS = 10_000L
        const val DEBOUNCE_DELAY_MS = 1_500L
        // Reset retry budget after this much continuous playback so a long
        // listening session that hits one network swap gets a full retry budget.
        const val STABLE_PLAYBACK_RESET_MS = 30_000L
        // A recognised stream that makes no sound in the buffer time plus this goes to libVLC instead.
        const val SILENT_START_MS = 5_000L
        // A player that gives up sooner after its start isn't reopened at its place again.
        const val MIN_REOPEN_MS = 10_000L
        // Networks can come and go while a phone changes over.
        const val NETWORK_COOLDOWN_MS = 5_000L
        val START_EVENTS = setOf(MediaPlayer.Event.Opening, MediaPlayer.Event.Buffering, MediaPlayer.Event.Playing)
    }

    // Network change monitoring — triggers immediate reconnect on wifi↔mobile swap
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private lateinit var networkCallback: ConnectivityManager.NetworkCallback
    private var networkReconnectAtMs = -NETWORK_COOLDOWN_MS

    // Audio focus
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // Pending resume after a TRANSIENT focus loss + duck state (beads_adagio-ir7.1).
    // Capture is cleared by user pause/stop, permanent loss and every play* entry.
    private val focus = FocusResumeState()
    // Last on-demand URL/start opened — needed to re-open after a long interruption
    // (or a loss that hit while the stream was still opening).
    private var onDemandStreamUrl: String? = null
    private var onDemandStartPositionMs: Long = 0L
    /** [IMedia.Stats.playedAbuffers] when [onDemandStartPositionMs] was set; every new item starts at 0. */
    private var buffersAtStartPosition = 0
    /** Whether [hasLanded] was true once since the last open or seek: it stays so. */
    private var landed = false
    private var onDemandPausedAtMs = 0L
    private class Cut(val atMs: Long) {
        var networkChangedSince = false
        /** Until then the network's return opens the file again; later it could surprise. */
        var reopenUntilMs = 0L
    }
    /** Where the stream of the loaded book or episode file was cut off last. */
    private var lastCut: Cut? = null
    private var networkChangedAtMs = -NETWORK_CUT_MS
    /** The stop after which a file is to open, while its address is asked for: see [openWithFreshUrl]. */
    private var awaitingUrlGen: Int? = null
    /** The listener moved in the loaded file, and [reopenAfterSeek] has not been tried for that yet. */
    private var mayReopenAfterSeek = false
    /** The Cast receiver was paused, here or there, and has not played since. */
    private var castPaused = false
    /** The episode or file ended, and the coordinator is finding out what comes next. */
    private var awaitingNext = false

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

    /** Headphones unplugged or Bluetooth gone: pause, as the listener would, instead of going on from the speaker. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (castOwnsTransport) return
            DebugLogger.log("Audio output gone, pausing", DebugLogger.Category.AUDIO)
            pause(outputGone = true)
        }
    }

    init {
        attachEventListener()
        ContextCompat.registerReceiver(
            context, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setupCastCallbacks()
        networkCallback = registerReconnectOnNetwork(connectivityManager) { scope.launch { handleNetworkAvailable() } }
    }

    private fun handleNetworkAvailable() {
        lastCut?.networkChangedSince = true
        if (isFailedOrCut() && _playbackSource.value is PlaybackSource.Audiobook &&
            SystemClock.elapsedRealtime() < (lastCut?.reopenUntilMs ?: 0)
        ) {
            listenerPause = 0 // one from before the listener chose it again
            return reopenOnDemand(_playbackSource.value, onDemandStartPositionMs, onDemandRate)
        }
        networkChangedAtMs = SystemClock.elapsedRealtime()
        val channel = _currentChannel.value ?: return
        val state = _playbackState.value
        if (!PlaybackContract.shouldReconnectOnNetwork(state, castManager.isCasting.value)) return
        if (pendingPlayJob?.isActive == true) return // about to connect anyway
        val now = SystemClock.elapsedRealtime()
        if (state !is PlaybackState.Error && now - networkReconnectAtMs < NETWORK_COOLDOWN_MS) return
        networkReconnectAtMs = now
        DebugLogger.log("Another network — reconnecting channel id=${channel.id}", DebugLogger.Category.PLAYER)
        // Through our own connection the player plays on from its buffer. Otherwise a fresh start.
        if (retryJob?.isActive != true && capture?.reconnect() == true) return
        playLiveNow(channel)
    }

    private fun setupCastCallbacks() {
        castManager.onCastSessionStarted = {
            try {
                castPaused = false
                // Transfer current local playback to Cast
                val channel = _currentChannel.value
                // Asleep, a session that reconnects by itself must not start playing: the next play casts.
                if (channel != null && _playbackState.value !is PlaybackState.Idle && !focus.sleepHold) {
                    DebugLogger.log("Cast connected — transferring channel id=${channel.id} to Cast", DebugLogger.Category.PLAYER)
                    // Stop local VLC playback but keep current channel
                    isSwitchingChannels = true
                    // The stop runs on vlc-player, outside this try: log a failure there
                    // instead of crashing, as before ir7.17 — Cast takes over regardless.
                    stopPlayer(rethrow = false)
                    stopBitratePolling()
                    listeningTimer.fold()
                    audioManager.abandonAudioFocusRequest(audioFocusRequest)
                    dropFocusCapture()
                    resetFocus()
                    cancelStartAfterCall() // the receiver plays it now
                    dropSetAside()
                    // Send to Cast
                    castManager.loadMedia(channel, liveStreamUrl(channel))
                }
            } catch (e: Exception) {
                DebugLogger.log("Cast session transfer error — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
            }
        }
        // Back after a drop: the receiver as the app last left it. A pause, the listener's or the timer's, may not
        // have arrived while suspended, so send it again; no load, which would autoplay (v41, 81t).
        castManager.onCastSessionResumed = {
            if (castPaused || focus.sleepHold) castManager.pauseOnFirstStatus() else castManager.onCastSessionStarted?.invoke()
        }
        castManager.onCastSessionEnded = {
            try {
                // Resume local playback if we had a channel
                val channel = _currentChannel.value
                if (channel != null && (focus.sleepHold || castPaused)) {
                    pauseRadioWithoutBuffer() // e.g. the receiver's idle timeout, long after it was paused
                } else if (channel != null) {
                    DebugLogger.log("Cast disconnected — resuming channel id=${channel.id} locally", DebugLogger.Category.PLAYER)
                    doPlay(channel)
                }
            } catch (e: Exception) {
                DebugLogger.log("Cast session resume error — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
            }
        }

        // Observe remote playback state to keep _playbackState in sync
        scope.launch {
            castManager.remotePlaybackState.collect { remoteState ->
                if (castManager.isCasting.value) {
                    _playbackState.value = remoteState
                    if (remoteState is PlaybackState.Paused) castPaused = true
                    if (remoteState is PlaybackState.Playing) castPaused = false
                    when (remoteState) {
                        is PlaybackState.Playing -> {
                            listeningTimer.start()
                        }
                        is PlaybackState.Paused, is PlaybackState.Idle, is PlaybackState.Error -> {
                            listeningTimer.fold()
                        }
                        else -> {}
                    }
                }
            }
        }
    }

    private fun buildLibVLC(): LibVLC {
        DebugLogger.log("Building LibVLC", DebugLogger.Category.VLC)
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
        // media (a switch, stop or capture already set state on Main).
        if (gens.isStale) return
        // S-1: an opening-state capture stopped the player; start events still
        // queued from before the stop must not overwrite Paused.
        if (focus.holdsStoppedPlayer && event.type in START_EVENTS) return
        // Even when dropped below: pausing right after a resume must not leave the new medium's end ignored.
        if (event.type == MediaPlayer.Event.Opening) {
            isSwitchingChannels = false
            pipe?.openedAtMs = SystemClock.elapsedRealtime()
        }
        // Paused for long, the server closed the stream: not the item's end. Play opens it again at
        // onDemandStartPositionMs. An interruption has its own way to do that.
        if (event.type in listOf(MediaPlayer.Event.EndReached, MediaPlayer.Event.EncounteredError) && hasReceivedPlayingEvent &&
            isOnDemand(_playbackSource.value) && _playbackState.value is PlaybackState.Paused && focus.capture == null
        ) {
            hasReceivedPlayingEvent = false
            return
        }
        if (timeShift?.isPaused == true) when (event.type) {
            in START_EVENTS -> return
            // The held player lost its input; resume re-opens from the buffer, or live.
            MediaPlayer.Event.EndReached, MediaPlayer.Event.EncounteredError -> {
                timeShift?.playerHeld = false
                return
            }
        }
        when (event.type) {
            MediaPlayer.Event.Opening -> {
                DebugLogger.log("Opening stream for channel id=${_currentChannel.value?.id}", DebugLogger.Category.VLC)
                if (!isBehind) _playbackState.value = PlaybackState.Buffering
            }
            MediaPlayer.Event.Buffering -> {
                val pct = event.buffering
                DebugLogger.log("Buffering ${pct}%", DebugLogger.Category.VLC)
                // Only show Buffering UI before the first Playing event.
                // Once playing, ignore sub-100% micro-buffer fluctuations.
                if (PlaybackContract.showsBuffering(pct, _playbackState.value)) {
                    _playbackState.value = PlaybackState.Buffering
                }
            }
            MediaPlayer.Event.Playing -> {
                DebugLogger.log("Playing channel id=${_currentChannel.value?.id}", DebugLogger.Category.VLC)
                hasReceivedPlayingEvent = true
                retryJob?.cancel()
                _playbackState.value = if (isBehind) PlaybackState.CatchingUp else PlaybackState.Playing
                // libVLC reads the buffer faster than real time, which isn't the station's bitrate.
                if (!isBehind) { startBitratePolling(); showLastStreamTitle() }
                listeningTimer.start()
                rejoiningChannelId?.let {
                    rejoiningChannelId = null
                    if (it == _currentChannel.value?.id) _timeShiftEvents.tryEmit(TimeShiftEvent.BackToLive)
                }
                // Reset retry budget only after sustained playback — protects against
                // a flaky stream that briefly connects between failures.
                stablePlaybackJob?.cancel()
                stablePlaybackJob = scope.launch {
                    delay(STABLE_PLAYBACK_RESET_MS)
                    val s = _playbackState.value
                    if (s is PlaybackState.Playing || s is PlaybackState.CatchingUp) {
                        connect.retries = 0
                        reducedBuffer = false // as iOS on its silent-dropout reconnect
                    }
                }
            }
            // Radio pauses only through pauseRadio(), which has set the state already; a late
            // event must not undo a quick resume.
            MediaPlayer.Event.Paused -> if (_playbackSource.value !is PlaybackSource.Radio) {
                DebugLogger.log("Paused", DebugLogger.Category.VLC)
                onDemandStartPositionMs = currentPositionMs()
                onDemandPausedAtMs = SystemClock.elapsedRealtime()
                _playbackState.value = PlaybackState.Paused
                stopBitratePolling()
                listeningTimer.fold()
            }
            // libVLC 3.x (ir7.17): Stopped only follows our own stop(), so it always
            // arrives while stale and is dropped above; natural ends send EndReached /
            // EncounteredError. The terminal mapping is kept for safety, not expected to fire.
            MediaPlayer.Event.Stopped -> {
                DebugLogger.log("Stopped", DebugLogger.Category.VLC)
                stopBitratePolling()
                listeningTimer.fold()
                when (terminalAction(TerminalEvent.Stopped)) {
                    TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                    TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                    TerminalAction.RetryZeroBytes -> retryOrFail("Stream ended")
                    TerminalAction.Default, TerminalAction.PlaySubItem, null -> Unit
                }
            }
            MediaPlayer.Event.EndReached -> when (terminalAction(TerminalEvent.EndReached)) {
                TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                // Radio 0 bytes (e.g. Icecast at its listener cap). The guard has
                // already excluded switching and the time-shift buffer.
                TerminalAction.RetryZeroBytes -> retryOrFail("Stream ended")
                TerminalAction.PlaySubItem -> playFirstSubItem()
                TerminalAction.Default -> handleEndReached()
                null -> Unit
            }
            MediaPlayer.Event.EncounteredError -> when (terminalAction(TerminalEvent.Error)) {
                // On-demand errors used to be dropped silently (channel-gated below).
                TerminalAction.FailNeverPlayed -> fail(NEVER_PLAYED_MESSAGE)
                TerminalAction.FailPlaybackError -> fail(PLAYBACK_ERROR_MESSAGE)
                null -> Unit
                else -> if (!isSwitchingChannels && _currentChannel.value != null) {
                    when {
                        reopenAtPosition() -> Unit
                        isBehind -> rejoinLive()
                        isSilentStart() -> playDirect("error before any sound")
                        else -> retryOrFail("Error")
                    }
                }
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
            isError = isFailedOrCut(),
            // baw.8/xp98: past the stop boundary (gens) an error is the new track's or book file's own,
            // even before its Opening; ignored it left the item in Buffering. Live keeps its retry path.
            switching = isSwitchingChannels && !(event == TerminalEvent.Error && isOnDemand(_playbackSource.value)),
            captured = focus.capture != null,
            bufferedFile = capture != null,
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
        // Opened again where it was cut off, and there is nothing left to play: handleEndReached() decides.
        if (event == TerminalEvent.EndReached && readBytes > 0 && isAtCut(onDemandStartPositionMs)) return TerminalAction.Default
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
            DebugLogger.log("Playlist entry rejected (not a stream scheme): ${UrlSanitizer.address(uri)}", DebugLogger.Category.VLC)
            return fail(NEVER_PLAYED_MESSAGE)
        }
        playlistExpansions++
        resolvedStreamUrl = (_playbackSource.value as? PlaybackSource.Radio)?.let { it.channel.streamURL to uri }
        DebugLogger.log("Playlist expanded — playing its first entry ${UrlSanitizer.address(uri)}", DebugLogger.Category.VLC)
        isSwitchingChannels = true // the ended parent's stop is ours, not a failure
        if (_playbackSource.value is PlaybackSource.Radio) return openLive(stopPlayer(), uri)
        val sub = Media(libVLC, Uri.parse(uri))
        applyOnDemandOptions(sub)
        openMedia(stopPlayer(), sub)
    }

    private fun liveStreamUrl(channel: Channel) = PlaybackContract.liveStreamUrl(channel.streamURL, resolvedStreamUrl?.first, resolvedStreamUrl?.second)

    /** Per-media options for a live stream ([doPlay] and its playlist entries). */
    private fun applyLiveOptions(media: IMedia) {
        val cachingMs = (liveBufferSeconds * 1000).toString()
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=$cachingMs")
        media.addOption(":live-caching=$cachingMs")
        media.addOption(":file-caching=$cachingMs") // what governs the pipe
        media.addOption(":no-video")
    }

    private fun applyOnDemandOptions(media: IMedia) {
        media.setHWDecoderEnabled(true, false)
        media.addOption(":no-video")
    }

    /** On-demand failure: halt, tell the user, never auto-advance. [paused]: shown as a pause that says why (a cut). */
    private fun fail(message: String, paused: Boolean = false) {
        if (reopenAfterSeek()) return
        stopBitratePolling()
        // Mid-track error: Retry re-opens at onDemandStartPositionMs, so keep our place.
        onDemandStartPositionMs = failurePositionMs(hasLanded(), playerTimeMs(), onDemandStartPositionMs)
        // S-A: un-played again, so currentPositionMs() reports the failure point
        // (not the dead player's -1 -> 0) to library save / audiobook sync.
        hasReceivedPlayingEvent = false
        if (!paused) return run { _playbackState.value = PlaybackState.Error(message) }
        _playbackState.value = PlaybackState.Paused // not the listener's: no listenerPause, no onHalt
        _pausedMessage.value = message
    }

    /** Failed, or paused by a cut: what an Error was before parity-gyw. */
    private fun isFailedOrCut() = _playbackState.value is PlaybackState.Error ||
        _pausedMessage.value.let { it != null && it != STARTS_AFTER_CALL }

    private fun isStreamed() = onDemandStreamUrl?.startsWith("http", ignoreCase = true) == true

    private fun isAtCut(positionMs: Long) =
        _playbackSource.value is PlaybackSource.Audiobook && lastCut?.let { abs(positionMs - it.atMs) <= SAME_PLACE_MS } == true

    /** Whether a stream ended before its file does: the signal or the server went away. */
    private fun wasCutOff(): Boolean {
        val source = _playbackSource.value
        // Music goes on to the next track, unless there is no network for that either.
        if (!isStreamed() || source !is PlaybackSource.Audiobook && connectivityManager.activeNetwork != null) return false
        val positionMs = currentPositionMs()
        val secondStop = isAtCut(positionMs) && lastCut?.networkChangedSince != true && connectivityManager.activeNetwork != null
        return !hasStreamEnded(positionMs, itemEndMs() ?: 0, playerLengthMs(), secondStop)
    }

    /**
     * A seek makes libVLC ask the server again, at the address the file was opened with. If the token in it has
     * expired the stream ends there, before more than a moment is heard, so the file is opened at the target with a
     * fresh address. Once for each seek. Returns whether it was.
     */
    private fun reopenAfterSeek(): Boolean {
        val heard = (mediaStats()?.playedAbuffers ?: 0) - buffersAtStartPosition
        val source = _playbackSource.value as? PlaybackSource.Audiobook ?: return false
        if (!mayReopenAfterSeek || heard >= LANDED_BUFFERS || listenerPause != 0 || isChoiceOpening()) return false
        reopenOnDemand(source, onDemandStartPositionMs, onDemandRate)
        return true
    }

    private fun cutOff() {
        if (reopenAfterSeek()) return
        DebugLogger.log("Stream cut off at ${currentPositionMs()}ms", DebugLogger.Category.PLAYER)
        if (_playbackSource.value !is PlaybackSource.Audiobook) return fail(CUT_OFF_MESSAGE)
        fail(BOOK_CUT_OFF_MESSAGE, paused = true)
        val cut = Cut(onDemandStartPositionMs).also { lastCut = it }
        if (isChoiceOpening()) return // that comes next, or nothing until the listener's play
        val now = SystemClock.elapsedRealtime()
        cut.reopenUntilMs = now + AUTO_START_LIMIT_MS
        // The network may have changed already while the player played on from its buffer.
        if (now - networkChangedAtMs < NETWORK_CUT_MS) {
            networkChangedAtMs = -NETWORK_CUT_MS
            reopenOnDemand(_playbackSource.value, onDemandStartPositionMs, onDemandRate)
        }
    }

    /** Live: checks the server and connects again as iOS does ([StationConnect]), else a terminal error. */
    private fun retryOrFail(reason: String) {
        val channel = _currentChannel.value ?: return
        val retryCount = connect.retries + 1
        DebugLogger.log("$reason for channel id=${channel.id} — checking the server (retry $retryCount/$MAX_RETRIES)", DebugLogger.Category.PLAYER)
        _playbackState.value = PlaybackState.Buffering
        retryJob?.cancel()
        // Stop, pause, a network change or another station cancel this, the server check included.
        retryJob = scope.launch {
            val message = connect.retryAfterFailure {
                probeServer(channel.streamURL).also { DebugLogger.log("Server check: ${StationConnect.statusForLog(it)}", DebugLogger.Category.PLAYER) }
            }
            if (message == null) return@launch doPlay(_currentChannel.value ?: return@launch)
            DebugLogger.log("$reason for channel id=${channel.id}: giving up", DebugLogger.Category.VLC)
            giveUp(message)
        }
    }

    private fun giveUp(message: String) {
        _playbackState.value = PlaybackState.Error(message)
        stopBitratePolling()
        endCapture() // libVLC can fail while our connection is fine
    }

    /** iOS retryAfterBufferingTimeout: 20 s without a byte, once more with a 3 s buffer, then give up. */
    private fun watchForNoData(gen: Int) = scope.launch {
        delay(StationConnect.NO_DATA_MS)
        if (!gens.isLatest(gen) || _playbackState.value !is PlaybackState.Buffering || retryJob?.isActive == true) return@launch
        val buffer = capture
        if (if (buffer != null) buffer.end > 0 else (mediaStats()?.readBytes ?: 0) != 0) return@launch
        val channel = _currentChannel.value ?: return@launch
        if (reducedBuffer) {
            DebugLogger.log("No data for 20 s with the reduced buffer either — giving up, channel id=${channel.id}", DebugLogger.Category.PLAYER)
            haltPlayer()
            return@launch giveUp(StationConnect.NO_DATA_MESSAGE)
        }
        DebugLogger.log("No data for 20 s — retrying with a $REDUCED_BUFFER_SECONDS s buffer, channel id=${channel.id}", DebugLogger.Category.PLAYER)
        reducedBuffer = true
        doPlay(channel)
    }

    private fun handleEndReached() {
        when (PlaybackContract.endReachedPolicy(_playbackSource.value)) {
            // On-demand content finished — library tracks auto-advance the
            // queue (baw.3.2); audiobook files chain the book's next file
            // via the coordinator (beads_adagio-59p.1.5).
            EndReachedPolicy.AutoAdvance -> if (!isSwitchingChannels) when {
                // The end beat the sleep timer's pause. If not playing, the server closed the paused stream.
                focus.sleepHold -> if (PlaybackContract.countsListening(_playbackState.value)) holdAtEnd()
                // A pending focus capture means we paused it — the item can't
                // have legitimately finished (server closed the paused stream).
                focus.capture != null -> Unit
                wasCutOff() -> cutOff()
                sleepRunner.firesAtEndOf(_playbackSource.value) -> holdAtEnd()
                else -> onDemandEnded()
            }
            // Live radio (or no source): unchanged behaviour — a live stream
            // should never legitimately end, so treat EndReached as transient.
            EndReachedPolicy.RetryAsError -> {
                // Ignore stale events from channel switches or user-initiated stop
                if (!isSwitchingChannels && _currentChannel.value != null) {
                    val buffer = capture
                    val continueAt = pipe?.continueAt
                    when {
                        // Not the end, only a break in the stream's timestamps.
                        buffer != null && continueAt != null -> openPipe(buffer, fromOffset = continueAt)
                        reopenAtPosition() -> Unit
                        // The stream is gone, and what was kept of it is played (E5).
                        isBehind -> rejoinLive()
                        isSilentStart() -> playDirect("ended before any sound")
                        // Live streams shouldn't legitimately end — treat as a transient
                        // failure (typical cause: network swap, e.g. wifi → mobile).
                        else -> retryOrFail("Stream ended")
                    }
                }
            }
        }
    }

    /** A book's or episode's file has ended and what follows has not opened yet, or could not be. */
    private fun isFindingNext() = awaitingNext && _playbackSource.value is PlaybackSource.Audiobook &&
        (_playbackState.value is PlaybackState.Buffering || _playbackState.value is PlaybackState.Error)

    override fun cancelReopen() {
        lastCut?.reopenUntilMs = 0
        if (awaitingUrlGen?.let(gens::isLatest) == true) {
            haltPlayer()
            _playbackState.value = PlaybackState.Paused
        }
    }

    override fun allowReopen() {
        lastCut?.reopenUntilMs = SystemClock.elapsedRealtime() + AUTO_START_LIMIT_MS
    }

    override fun giveUpNext(message: String) {
        if (!isFindingNext()) return
        onDemandStartPositionMs = itemEndMs() ?: return
        hasReceivedPlayingEvent = false
        _playbackState.value = PlaybackState.Error(message)
    }

    private fun onDemandEnded() {
        DebugLogger.log("On-demand item ended, auto-advancing", DebugLogger.Category.VLC)
        // Finding the next episode can take a moment; the sleep timer must not fire into it.
        _playbackState.value = PlaybackState.Buffering
        when (_playbackSource.value) {
            is PlaybackSource.Audiobook -> {
                awaitingNext = true
                onAudiobookFileEnded?.invoke()
            }
            else -> notChosen { onLibraryTrackEnded?.invoke() } // the next track, or a stop after the last
        }
    }

    // ---- sleep timer (beads_adagio-g9y) --------------------------------------

    /** Whether the listener hears something: playing, and not stalled (libVLC stays Playing while it refills its buffer). */
    private fun isAudible(): Boolean {
        if (!PlaybackContract.countsListening(_playbackState.value)) return false
        if (castOwnsTransport) return true.also { keepAwakeForCastTimer() }
        val buffers = mediaStats()?.playedAbuffers ?: 0
        val now = SystemClock.elapsedRealtime()
        if (buffers == 0) { // a new item, not heard yet
            audibleBuffers = 0
            return false
        }
        if (buffers != audibleBuffers) {
            audibleBuffers = buffers
            audibleAtMs = now
        }
        return now - audibleAtMs < STALL_MS
    }

    /**
     * While casting this device plays nothing, so nothing else keeps the CPU awake for the timer. Called
     * when the receiver starts to play and on every tick from then on; runs out by itself.
     */
    private fun keepAwakeForCastTimer() {
        if (castOwnsTransport && PlaybackContract.countsListening(_playbackState.value) && sleepRunner.timer.value != SleepTimer.Off) {
            castSleepWakeLock.acquire(10_000L)
        }
    }

    /** The player's own volume: ducking and the sleep timer's fade. Never the system volume. */
    private fun applyVolume() {
        val percent = (if (focus.isDucking) 40 else 100) * sleepVolume / 100
        command { it.setVolume(percent) }
    }

    /** The timer fired: pause, so that only the listener's own play starts anything again. */
    private fun sleepPause(fired: SleepTimer) {
        DebugLogger.log("Sleep timer fired: $fired", DebugLogger.Category.PLAYER)
        val source = _playbackSource.value
        // With one file per chapter, the next chapter is the next file: this one's end is no place to play on from.
        if (fired is SleepTimer.EndOfChapter && source is PlaybackSource.Audiobook &&
            fired.chapterEnd >= source.fileEndSeconds - SleepTimer.CHAPTER_TOLERANCE_SECONDS
        ) return holdAtEnd()
        // The next play starts with the next chapter, not a moment into it.
        val chapterEndMs = (source as? PlaybackSource.Audiobook)?.let { book ->
            (fired as? SleepTimer.EndOfChapter)?.let { ((it.chapterEnd - book.fileStartSeconds) * 1000).toLong() }
        }?.takeIf { currentPositionMs() - it < FAR_PAST_MS } // never give up progress for a wrong chapter end
        val positionMs = chapterEndMs ?: currentPositionMs()
        if (isAtEnd(positionMs)) return holdAtEnd()
        pause(buffer = false)
        chapterEndMs?.let(::seekToPositionMs)
        // As after an interruption: by morning the server may have closed the stream, so play may have to re-open it.
        if (source is PlaybackSource.Library || source is PlaybackSource.Audiobook) {
            focus.capture(source, onDemandStreamUrl, positionMs, onDemandRate)
        }
        focus.holdForSleep()
    }

    /** The item ended under the sleep timer, or was paused before the next one: stay on it, paused at its end. */
    private fun holdAtEnd() {
        DebugLogger.log("Paused at the end of the item", DebugLogger.Category.PLAYER)
        awaitingNext = false
        listenerPause = ++pauses
        val endMs = itemEndMs() ?: return
        focus.cancel()
        haltPlayer()
        heldAtEnd = true
        onDemandStartPositionMs = endMs
        hasReceivedPlayingEvent = false
        focus.holdForSleep()
        stopBitratePolling()
        _playbackState.value = PlaybackState.Paused
    }

    /** Where the loaded file ends; null for radio, 0 if its length isn't known. */
    private fun itemEndMs(): Long? = when (val source = _playbackSource.value) {
        is PlaybackSource.Audiobook -> ((source.fileEndSeconds - source.fileStartSeconds) * 1000).toLong()
        is PlaybackSource.Library -> maxOf(playerLengthMs(), (source.currentTrack.duration ?: 0) * 1000L)
        is PlaybackSource.Radio, null -> null
    }

    /** The player knows its file best. Metadata can be short, so a position past that end isn't the end. */
    private fun isAtEnd(positionMs: Long): Boolean {
        val metadataEndMs = itemEndMs() ?: return false
        val lengthMs = playerLengthMs()
        return if (lengthMs > 0) lengthMs - positionMs <= SleepTimer.END_MS
        else metadataEndMs > 0 && metadataEndMs - positionMs in 0..SleepTimer.END_MS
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
        // Applies from the next start, never restarting what plays (parity-t68.62): the caching options belong to each opened stream ([applyLiveOptions]).
        bufferDurationSeconds = seconds.coerceIn(AppSettings.BUFFER_SECONDS)
    }

    fun setChannelList(channels: List<Channel>) {
        _channelList.value = channels
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                DebugLogger.log("Audio focus gained", DebugLogger.Category.AUDIO)
                // Un-duck AND resume: a duck can be followed by a transient loss.
                val gain = focus.onGain(_playbackSource.value, restartAfterMs())
                if (gain.restoreVolume) applyVolume()
                gain.plan?.let { notChosen { applyFocusResumePlan(it) } }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                DebugLogger.log("Audio focus lost permanently", DebugLogger.Category.AUDIO)
                if (PlaybackContract.pausesOnFocusLoss(_playbackSource.value, _playbackState.value)) {
                    pauseRadio()
                    cancelStartAfterCall() // as pause() does for the rest (#172)
                    playsThroughCall = false
                    resetFocus() // after the pause: it restores a ducked volume
                } else if (isOnDemand(_playbackSource.value)) {
                    // Paused in place, timer frozen, only the listener's play resumes, as on iOS (parity-t68.59).
                    // A pause of theirs: it cancels any capture, and a book still opening stays held.
                    pause()
                    if (focus.endDuck()) applyVolume() // after the pause; a sleep hold stays
                } else {
                    stop()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                DebugLogger.log("Audio focus lost transiently", DebugLogger.Category.AUDIO)
                val source = _playbackSource.value
                val playing = playerIsPlaying()
                val opening = isOpeningOnDemand(source, _playbackState.value, playing, hasReceivedPlayingEvent)
                if (source is PlaybackSource.Radio) {
                    // Still connecting too: it must not start during a call, but live after it.
                    if (PlaybackContract.countsListening(_playbackState.value) || _playbackState.value is PlaybackState.Buffering) {
                        pauseRadio(interrupted = true) // before capturing: it drops any pending capture
                        focus.capture(source, streamUrl = null, positionMs = 0L, rate = 1f)
                    }
                } else if (source != null && (playing || opening)) {
                    val positionMs = currentPositionMs() // pending start while opening
                    val rate = onDemandRate
                    notChosen { pause() } // before capturing: pause() drops any pending capture
                    focus.capture(source, onDemandStreamUrl, positionMs, rate, playerStopped = opening)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                DebugLogger.log("Audio focus ducking", DebugLogger.Category.AUDIO)
                if (playerIsPlaying()) {
                    focus.duck()
                    applyVolume()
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
            FocusResumePlan.ResumeRadio -> resumeRadio()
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
            is PlaybackSource.Library -> startLibraryTrack(url, source, positionMs, isReopen = true)
            is PlaybackSource.Audiobook -> openAudiobookFile(url, source, positionMs, rate, renewUrl = true)
            is PlaybackSource.Radio, null -> Unit // unreachable: radio plans ResumeRadio
        }
    }

    /** Focus is gone: nothing resumes, and no gain will follow to end a duck. */
    private fun resetFocus() {
        val wasDucking = focus.isDucking
        focus.reset()
        if (wasDucking) applyVolume()
    }

    /** Cancels a pending focus resume and closes radio's capture with its buffer. */
    private fun dropFocusCapture() {
        focus.cancel()
        endCapture()
    }

    // ---- radio (beads_adagio-6ir) ------------------------------------------

    /** Opens a live station, or a playlist's entry for it, after [gen]'s stop: through our capture if it can be buffered. */
    private fun openLive(gen: Int, url: String) {
        endCapture()
        if (!saveAudioWhenPaused || url in directUrls) return openDirect(gen, url)
        lateinit var buffer: TimeShiftBuffer
        buffer = TimeShiftBuffer(
            File(timeShiftDir, UUID.randomUUID().toString()), timeShiftClient, url, SystemClock::elapsedRealtime,
            bufferMs = liveBufferSeconds * 1000L, userAgent = userAgent,
            onEvent = { event -> mainHandler.post { if (capture === buffer) handleCapture(buffer, event, gen, url) } },
        )
        capture = buffer
        // Connect only once libVLC has let go: many providers allow one connection per account.
        playerThread.run("capture") { buffer.start() }
    }

    private fun openDirect(gen: Int, url: String) {
        val media = Media(libVLC, Uri.parse(url))
        applyLiveOptions(media)
        followTitles(media, gen, Uri.parse(url).lastPathSegment)
        openMedia(gen, media)
    }

    /** As iOS mediaMetaDataDidChange: the title libVLC finds in [media], e.g. an Icecast station's on the direct path. */
    private fun followTitles(media: IMedia, gen: Int, fileName: String?) {
        val channel = _currentChannel.value
        media.setEventListener { event ->
            if (event.type != IMedia.Event.MetaChanged) return@setEventListener
            // Read in the callback, before the hop: by then a newer open may have released the medium.
            val nowPlaying = media.getMeta(IMedia.Meta.NowPlaying)
            val metaTitle = media.getMeta(IMedia.Meta.Title)
            val metaArtist = media.getMeta(IMedia.Meta.Artist)
            scope.launch {
                // Another medium since, or behind live: what is on air isn't what is heard (iOS radioDelay).
                if (gens.isStale || !gens.isLatest(gen) || isBehind) return@launch
                // A zap's debounce: the last station's medium still plays, and its song isn't the chosen one's.
                if (channel == null || _currentChannel.value?.isSameStation(channel) != true) return@launch
                val title = StreamTitles.fromMeta(nowPlaying, metaTitle, metaArtist, _currentChannel.value?.name, fileName)
                // On the buffered path the titles come from the capture, and "nothing in the pipe" must not clear them.
                if (title == null && capture != null) return@launch
                _streamTitle.value = title
                if (title != null) lastStreamTitle = title
            }
        }
    }

    private fun handleCapture(buffer: TimeShiftBuffer, event: TimeShiftBuffer.Event, gen: Int, url: String) {
        when (event) {
            TimeShiftBuffer.Event.Playable -> {
                openPipe(buffer)
            }
            is TimeShiftBuffer.Event.Direct -> {
                DebugLogger.log("TimeShift: playing directly: ${event.reason}", DebugLogger.Category.TIMESHIFT)
                directUrls += url
                when {
                    // Nothing has been opened yet, so it is still this start.
                    pipe == null -> { endCapture(); openDirect(gen, url) }
                    timeShift == null -> playDirect(event.reason)
                }
            }
            // As iOS: followed only while live, not paused or behind.
            is TimeShiftBuffer.Event.Title -> {
                val title = StreamTitles.split(event.text)
                lastStreamTitle = title // a blank one too: the station says nothing is on
                if (timeShift?.isPaused != true && !isBehind) _streamTitle.value = title
            }
            TimeShiftBuffer.Event.Failed -> {
                endCapture()
                isSwitchingChannels = false // the station has been tried: libVLC's Opening says so on the direct path
                // As when libVLC finds out itself ([terminalAction]).
                retryOrFail("Connection failed")
            }
        }
    }

    /** The buffered path doesn't work for this station: restart it on the direct one. */
    private fun playDirect(reason: String) {
        val channel = _currentChannel.value ?: return
        DebugLogger.log("TimeShift: restarting directly: $reason", DebugLogger.Category.TIMESHIFT)
        capture?.let { directUrls += it.url }
        doPlay(channel)
    }

    /** Starts a player on the capture, through a pipe that keeps following it. See [TimeShiftBuffer.copyTo]. */
    private fun openPipe(buffer: TimeShiftBuffer, fromMs: Long? = null, fromOffset: Long = 0) {
        val (readEnd, writeEnd) = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: IOException) {
            DebugLogger.log("TimeShift: no pipe: ${e.javaClass.simpleName}", DebugLogger.Category.TIMESHIFT)
            return playDirect("no pipe")
        }
        val gen = haltPlayer()
        val newPipe = Pipe(readEnd, isFirst = fromMs == null && fromOffset == 0L)
        pipe = newPipe
        thread(name = "timeshift-feed") {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { sink ->
                    newPipe.continueAt = buffer.copyTo(sink, fromMs, fromOffset) { starvedAfterMs }
                    newPipe.isFinished = true // before the sink is closed, which ends the player
                }
            } catch (_: IOException) {
                // libVLC stopped and the read end was closed.
            }
        }
        val media = Media(libVLC, readEnd.fileDescriptor)
        applyLiveOptions(media)
        media.addOption(":demux=${buffer.demux}")
        followTitles(media, gen, null)
        openMedia(gen, media)
        silentStartJob?.cancel()
        silentStartJob = scope.launch {
            delay(liveBufferSeconds * 1000L + SILENT_START_MS)
            if (pipe !== newPipe || heardAudio()) return@launch
            if (newPipe.isFirst) playDirect("fed but silent") else rejoinLive()
        }
    }

    /** libVLC stopped although its pipe goes on: a new player takes over where it was. False = not worth it, or not again. */
    private fun reopenAtPosition(): Boolean {
        val buffer = capture ?: return false
        val ended = pipe ?: return false
        val now = SystemClock.elapsedRealtime()
        if (ended.isFinished || !heardAudio() || now - ended.openedAtMs < MIN_REOPEN_MS) return false
        DebugLogger.log("TimeShift: the player stopped by itself, reopening", DebugLogger.Category.TIMESHIFT)
        openPipe(buffer, fromMs = now - (timeShift?.lagMs ?: 0L) - buffer.cushionMs)
        if (!isBehind) _playbackState.value = PlaybackState.Buffering
        return true
    }

    /** For the feeder: how long without data until it gives up on the stream. Never while live or paused. */
    @Volatile private var starvedAfterMs = Long.MAX_VALUE

    /** The pipe's player has made a sound. */
    private fun heardAudio() = !gens.isStale && pipe?.opened == true && (mediaStats()?.playedAbuffers?.toUInt() ?: 0u) > 0u

    /** We recognised the stream, but libVLC hasn't played any of it. */
    private fun isSilentStart() = pipe?.isFirst == true && !heardAudio()

    /** Pauses radio that is starting, playing or failed; on the buffered path the capture goes on. */
    private fun pauseRadio(interrupted: Boolean = false) {
        focus.cancel()
        val state = _playbackState.value
        if (state is PlaybackState.Paused) {
            // A user pause, or the interruption turning permanent: stays paused, keeps the buffer (E11, E12).
            timeShift?.let { it.interrupted = interrupted; updateHold(it) }
            return
        }
        // Failed: nothing is playing, but the network coming back must not start it (see handleNetworkAvailable).
        if (state is PlaybackState.Error) return pauseRadioWithoutBuffer()
        if (!PlaybackContract.countsListening(state) && state !is PlaybackState.Buffering) return
        val buffer = capture
        val heard = heardAudio()
        if (buffer == null || (timeShift == null && !heard)) return pauseRadioWithoutBuffer()
        val playerEnded = retryJob?.isActive == true
        retryJob?.cancel()
        val shift = timeShift ?: TimeShift().also { timeShift = it }
        val now = SystemClock.elapsedRealtime()
        shift.heardAtMs = now - shift.lagMs
        shift.pausedAtMs = now
        shift.interrupted = interrupted
        // Not isPlaying: it lags behind a quick resume. A player that is still opening can't be paused reliably.
        shift.playerHeld = heard && !playerEnded
        if (shift.playerHeld) command { it.pause() } else haltPlayer()
        buffer.behind = true
        starvedAfterMs = Long.MAX_VALUE
        stopBitratePolling()
        _playbackState.value = PlaybackState.Paused
        captureWakeLock.acquire(TimeShiftPolicy.IDLE_LIMIT_MS + 60_000L)
        shift.holdJob = scope.launch {
            while (timeShift === shift || setAside?.shift === shift) {
                updateHold(shift)
                delay(1_000L)
            }
        }
    }

    /**
     * Plain Paused: player stopped, nothing captured, the next play is live. For the direct path, a
     * station not heard yet, the idle limit, and the sleep timer.
     */
    private fun pauseRadioWithoutBuffer() {
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        rejoiningChannelId = null
        haltPlayer()
        endCapture() // after the stop: this waits for our connection
        stopBitratePolling()
        _playbackState.value = PlaybackState.Paused
    }

    /** Stops libVLC ourselves: whatever it still emits is not a failure. */
    private fun haltPlayer(): Int {
        isSwitchingChannels = true
        return stopPlayer()
    }

    private fun updateHold(shift: TimeShift) {
        val aside = setAside?.takeIf { it.shift === shift }
        val buffer = aside?.capture ?: capture ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - shift.heardAtMs >= TimeShiftPolicy.MIN_MS) buffer.keep() // a quick pause never touches storage
        when (val action = TimeShiftPolicy.holdAction(now - shift.pausedAtMs, shift.heardAtMs, shift.interrupted, buffer.snapshot())) {
            TimeShiftPolicy.HoldAction.Discard -> {
                DebugLogger.log("TimeShift: discarding buffer after ${now - shift.pausedAtMs}ms paused", DebugLogger.Category.TIMESHIFT)
                if (aside != null) dropSetAside() else pauseRadioWithoutBuffer()
            }
            is TimeShiftPolicy.HoldAction.Show -> if (aside == null) _timeShiftStatus.value = action.status
        }
    }

    private fun resumeRadio() {
        val channel = _currentChannel.value ?: return
        val shift = timeShift
        val buffer = capture
        if (shift == null || buffer == null) return playLiveNow(channel)
        startPlaybackService() // Android 16 stops it 10 min into a pause; the buffer outlives it
        val now = SystemClock.elapsedRealtime()
        val plan = TimeShiftPolicy.resumePlan(shift.playerHeld, now - shift.pausedAtMs, shift.heardAtMs, buffer.snapshot())
        DebugLogger.log("TimeShift: resume after ${now - shift.pausedAtMs}ms: $plan", DebugLogger.Category.TIMESHIFT)
        when (plan) {
            TimeShiftPolicy.ResumePlan.GoLive -> return playLiveNow(channel)
            TimeShiftPolicy.ResumePlan.InPlace -> {
                command { it.play() }
                listeningTimer.start() // heard at once; libVLC sends no Playing event if it merges a quick pause and play
            }
            is TimeShiftPolicy.ResumePlan.Reopen -> {
                shift.heardAtMs = plan.heardAtMs
                openPipe(buffer, fromMs = plan.heardAtMs - buffer.cushionMs)
                if (capture !== buffer) return // no pipe: restarted live
            }
        }
        endHold(shift)
        shift.lagMs = now - shift.heardAtMs
        buffer.behind = isBehind
        starvedAfterMs = TimeShiftPolicy.starvedAfterMs(shift.lagMs, buffer.cushionMs)
        if (!isBehind) { // too short to speak of (E18), but it adds up
            _timeShiftStatus.value = null
            _playbackState.value = PlaybackState.Playing
            startBitratePolling()
            _streamTitle.value = lastStreamTitle // the song may have changed while paused, or been blanked
            return
        }
        val delayMs = TimeShiftPolicy.delayMs(shift.heardAtMs, now)
        _streamTitle.value = null // titles aren't followed while behind, so this one would go stale (as iOS)
        _playbackState.value = PlaybackState.CatchingUp
        _timeShiftStatus.value = TimeShiftStatus(TimeShiftStatus.Mode.Behind, delayMs)
        _timeShiftEvents.tryEmit(TimeShiftEvent.Resumed(delayMs))
    }

    /** Android refuses this from the background, e.g. when a long call ends after it stopped the service. */
    private fun startPlaybackService() {
        try {
            ContextCompat.startForegroundService(context, Intent(context, AudioPlaybackService::class.java))
        } catch (e: IllegalStateException) {
            DebugLogger.log("Playing without the foreground service: ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
        }
    }

    /** The buffer can't be played on, mostly because the stream dropped and it is played out: reconnect live, then say so. */
    private fun rejoinLive() {
        val channel = _currentChannel.value ?: return
        val wasBehind = isBehind
        DebugLogger.log("TimeShift: rejoining live", DebugLogger.Category.TIMESHIFT)
        playLiveNow(channel)
        if (wasBehind) rejoiningChannelId = channel.id
    }

    /** [playFromLive] without the channel-switch debounce: the same station, live, as a fresh start. */
    private fun playLiveNow(channel: Channel) {
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        connect.retries = 0
        hasReceivedPlayingEvent = false
        doPlay(channel)
    }

    private fun endHold(shift: TimeShift) {
        shift.holdJob?.cancel()
        shift.pausedAtMs = 0L
        if (captureWakeLock.isHeld) captureWakeLock.release()
    }

    /** Leaves the buffered path, whatever state it is in: connection, buffer and files. */
    private fun endCapture() {
        timeShift?.let(::endHold)
        timeShift = null
        starvedAfterMs = Long.MAX_VALUE
        silentStartJob?.cancel()
        _timeShiftStatus.value = null
        val buffer = capture ?: return
        capture = null
        closeCapture(buffer)
    }

    private fun closeCapture(buffer: TimeShiftBuffer) {
        buffer.close()
        // Whatever is opened next must not overlap with it.
        playerThread.run("close capture") { buffer.awaitDisconnected() }
    }

    /** In a call, the interrupted station's saved audio is not given up for a choice that can't start yet. */
    private fun setAsideSavedAudio() {
        if (!callHolds() || setAside != null) return
        val shift = timeShift?.takeIf { it.isPaused } ?: return
        setAside = SetAside(_currentChannel.value ?: return, capture ?: return, shift)
        capture = null // its events are ignored meanwhile, see openLive
        timeShift = null
        _timeShiftStatus.value = null
        watchCall()
    }

    private fun dropSetAside() {
        val aside = setAside ?: return
        setAside = null
        endHold(aside.shift)
        closeCapture(aside.capture)
    }

    /** The listener chose what is being loaded: in a call it starts once the call is over, instead of what it interrupted. */
    private fun markChoice() {
        startAfterCall = callHolds() && !castManager.isCasting.value // a receiver plays it at once, away from the call
        if (!startAfterCall) return
        focus.cancel()
        watchCall()
    }

    /** Whether a call holds back this start: it stays loaded and paused, see [markChoice]. */
    private fun heldByCall(): Boolean {
        if (!callHolds()) return false.also { if (!isInCall()) startAfterCall = false }
        DebugLogger.log("In a call: held back, a choice starts after it", DebugLogger.Category.AUDIO)
        _playbackState.value = PlaybackState.Paused
        if (startAfterCall) _pausedMessage.value = STARTS_AFTER_CALL
        return true
    }

    private fun watchCall() {
        if (callWatch?.isActive == true) return
        callWatch = scope.launch {
            // ponytail: polls the mode; AudioManager.OnModeChangedListener would do, but needs Android 12.
            // Focus too: the phone app may give it back just after the mode.
            while (isInCall() || startAfterCall && !requestFocus()) delay(1_000L)
            playsThroughCall = false
            onCallEnded()
        }
    }

    private fun onCallEnded() {
        setAside?.let { aside ->
            setAside = null
            val loaded = (_playbackSource.value as? PlaybackSource.Radio)?.channel
            if (loaded?.isSameStation(aside.channel) == true && capture == null) {
                aside.shift.playerHeld = false // the player has been stopped since
                capture = aside.capture
                timeShift = aside.shift
            } else {
                endHold(aside.shift)
                closeCapture(aside.capture)
            }
        }
        if (!startAfterCall) return
        cancelStartAfterCall()
        DebugLogger.log("Call over: starting what was chosen during it", DebugLogger.Category.AUDIO)
        resume()
    }

    /**
     * A station was chosen, in any list or the car. One that is already on carries on (time-shift spec
     * §3): paused, it resumes from its saved audio; connecting or playing, live or behind, it is left alone.
     */
    fun play(channel: Channel) {
        listenerChoices++
        markChoice()
        val state = _playbackState.value
        val hasSavedAudio = state is PlaybackState.Paused && timeShift != null
        if (_currentChannel.value?.isSameStation(channel) == true && !castManager.isCasting.value &&
            (hasSavedAudio || state is PlaybackState.Buffering || PlaybackContract.countsListening(state))
        ) {
            DebugLogger.log("play(): channel id=${channel.id} is already on (${state::class.simpleName})", DebugLogger.Category.PLAYER)
            // Next and previous go from where it was chosen, which may list it under another id.
            _currentChannel.value = channel
            lastChannel = channel
            _playbackSource.value = PlaybackSource.Radio(channel)
            if (hasSavedAudio) resume()
            if (startAfterCall) _pausedMessage.value = STARTS_AFTER_CALL // resume() is held back
            return
        }
        playFromLive(channel)
    }

    /**
     * For a start without the user's tap: asks before anything is loaded. Android 15 refuses an app that has
     * neither a screen nor a foreground service, and a refused item would stay loaded, silent.
     */
    fun requestFocus(): Boolean = castManager.isCasting.value ||
        audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    /** Nothing started after [requestFocus]. */
    fun abandonFocus() {
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
    }

    /** Drops a deleted account's stations, or with null all: next and previous must not play them (parity-t68.58). */
    fun forgetChannels(accountId: String?) {
        fun isGone(channel: Channel) = accountId == null || channel.accountId == accountId
        _channelList.value = _channelList.value.filterNot(::isGone)
        if (lastChannel?.let(::isGone) == true) lastChannel = null
    }

    /** The startup station, when the app or the car comes up. Not over anything loaded, paused or not. */
    fun playStartupStation(channel: Channel, channelList: List<Channel>) {
        if (_playbackSource.value != null || _currentChannel.value != null || isOpeningBook()) return
        setChannelList(channelList)
        playFromLive(channel)
    }

    /** Starts [channel] live, even if it is already on. */
    fun playFromLive(channel: Channel) {
        DebugLogger.log("playFromLive(): channelId=${channel.id}, buffer=${bufferDurationSeconds}s, url=${UrlSanitizer.address(channel.streamURL)}", DebugLogger.Category.PLAYER)

        lastChannel = channel
        listenerPause = 0
        lastCut = null
        // Cancel any pending debounced play
        pendingPlayJob?.cancel()
        setAsideSavedAudio()
        dropFocusCapture()
        focus.releaseSleepHold()

        // Reset retry state for new channel
        rejoiningChannelId = null
        reducedBuffer = false
        connect.retries = 0
        hasReceivedPlayingEvent = false
        retryJob?.cancel()

        // Debounce rapid channel switches (e.g. repeated next/prev presses)
        val isAlreadyPlaying = _currentChannel.value != null
        val timeSinceTeardown = System.currentTimeMillis() - lastTeardownTime
        val shouldDebounce = isAlreadyPlaying || (lastTeardownTime > 0 && timeSinceTeardown < DEBOUNCE_WINDOW_MS)
        if (shouldDebounce) {
            DebugLogger.log("Debouncing play for channel id=${channel.id} (alreadyPlaying=$isAlreadyPlaying, timeSinceTeardown=${timeSinceTeardown}ms)", DebugLogger.Category.PLAYER)
            // Guard against stale VLC events during the debounce window —
            // doPlay() will handle the actual stop when the delay expires.
            isSwitchingChannels = true
            load(channel)
            _playbackState.value = PlaybackState.Buffering
            pendingPlayJob = scope.launch {
                delay(DEBOUNCE_DELAY_MS)
                doPlay(_currentChannel.value ?: return@launch) // chosen again meanwhile, it may have another id
            }
        } else {
            doPlay(channel)
        }
    }

    /** Makes [channel] the loaded station: what pause, play and the other controls apply to from now on. */
    private fun load(channel: Channel) {
        val source = PlaybackSource.Radio(channel)
        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source))
        _streamTitle.value = null // never the last station's song on this one
        if (_currentChannel.value?.let { it.id == channel.id && it.accountId == channel.accountId } != true) lastStreamTitle = null // the same one: Back to live, rejoin
        _currentChannel.value = channel
        _playbackSource.value = source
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
        castPaused = false

        load(channel)
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()

        startPlaybackService()

        if (castManager.isCasting.value) {
            DebugLogger.log("doPlay(): casting channel id=${channel.id} to Cast device", DebugLogger.Category.PLAYER)
            // Casting from the start: VLC never opens the playlist, so the receiver gets the
            // channel URL as before (ponytail: a .pls/.m3u station won't play on Cast until
            // it was played locally first; resolving it here would need our own fetch+parse).
            castManager.loadMedia(channel, liveStreamUrl(channel))
            return
        }
        if (heldByCall()) return

        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Play blocked — audio focus denied (another app has focus)", DebugLogger.Category.AUDIO)
            _playbackState.value = PlaybackState.Idle
            return
        }

        watchForNoData(gen)
        openLive(gen, channel.streamURL)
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
        listenerChoices++
        markChoice()
        listenerPause = 0
        lastCut = null
        startLibraryTrack(streamUrl, source, startPositionMs, isReopen = false)
    }

    /** [isReopen]: resuming the same track (focus restart, error retry) keeps the session timer. */
    private fun startLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long, isReopen: Boolean) {
        DebugLogger.log(
            "playLibraryTrack(): track=${source.currentTrack.title}, index=${source.index}/${source.queue.size}, startPositionMs=$startPositionMs",
            DebugLogger.Category.PLAYER,
        )
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        connect.retries = 0
        hasReceivedPlayingEvent = false

        // Guard against stale VLC events FIRST, before updating state.
        isSwitchingChannels = true
        setAsideSavedAudio()
        val gen = stopPlayer()
        stopBitratePolling()
        dropFocusCapture()
        focus.releaseSleepHold()
        onDemandStreamUrl = streamUrl
        onDemandStartPositionMs = startPositionMs
        buffersAtStartPosition = 0
        landed = false
        awaitingNext = false
        playlistExpansions = 0
        resolvedStreamUrl = null

        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source, isReopen))
        // Library, not radio: clear the channel so live-only logic (network
        // reconnect, EndReached-as-error, XM polling) stays dormant.
        _currentChannel.value = null
        _playbackSource.value = source
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()

        startPlaybackService()
        if (heldByCall()) return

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
        renewUrl: Boolean,
        paused: Boolean,
    ) {
        if (!paused) listenerPause = 0
        if (!paused) markChoice()
        val last = _playbackSource.value as? PlaybackSource.Audiobook
        if (last == null || last.libraryItemId != source.libraryItemId || last.episodeId != source.episodeId ||
            last.fileStartSeconds != source.fileStartSeconds
        ) lastCut = null
        lastCut?.reopenUntilMs = 0
        openAudiobookFile(streamUrl, source, startPositionMs, rate, renewUrl, paused)
    }

    /** [playAudiobookFile], also for the same file again after a break: that keeps what is known about it. */
    private fun openAudiobookFile(
        streamUrl: String,
        source: PlaybackSource.Audiobook,
        startPositionMs: Long,
        rate: Float,
        renewUrl: Boolean,
        paused: Boolean = false,
    ) {
        DebugLogger.log(
            "playAudiobookFile(): book=${source.bookTitle}, startPositionMs=$startPositionMs, rate=$rate, paused=$paused",
            DebugLogger.Category.PLAYER,
        )
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        connect.retries = 0
        hasReceivedPlayingEvent = false

        // Guard against stale VLC events FIRST, before updating state.
        isSwitchingChannels = true
        setAsideSavedAudio()
        val gen = stopPlayer()
        stopBitratePolling()
        dropFocusCapture()
        focus.releaseSleepHold()
        onDemandStreamUrl = streamUrl
        onDemandStartPositionMs = startPositionMs
        buffersAtStartPosition = 0
        landed = false
        mayReopenAfterSeek = false
        awaitingNext = false
        playlistExpansions = 0
        resolvedStreamUrl = null
        onDemandRate = rate

        startListeningSession(PlaybackContract.resetsListeningTime(_playbackSource.value, source))
        // On-demand, not radio: clear the channel so live-only logic stays dormant.
        _currentChannel.value = null
        _playbackSource.value = source
        // beads_adagio-zd9v: loaded but not opened, as after a pause while opening; play opens it at the new place.
        if (paused) return run { _playbackState.value = PlaybackState.Paused }
        _playbackState.value = PlaybackState.Buffering
        _bitrateKbps.value = 0f
        peakBitrateKbps = 0f
        _streamStartedAt.value = System.currentTimeMillis()

        startPlaybackService()
        if (heldByCall()) return

        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Audiobook play blocked — audio focus denied", DebugLogger.Category.AUDIO)
            // Not Idle, which ends the book's session: play opens it here.
            _playbackState.value = PlaybackState.Paused
            return
        }

        // No address yet (beads_adagio-9m6w): only a new one can open it.
        if (renewUrl && (isStreamed() || streamUrl.isEmpty())) openWithFreshUrl(gen) else openAudiobookMedia(gen)
    }

    /**
     * The token in a streamed file's address may have expired since the book was opened, so a new address is asked
     * for first: on every reopen, and for every next file. Anything that opens or stops the player meanwhile, such as
     * a pause, takes the place of [gen].
     */
    private fun openWithFreshUrl(gen: Int) {
        val freshUrl = freshAudiobookUrl ?: return openAudiobookMedia(gen)
        awaitingUrlGen = gen
        scope.launch {
            // Apart, as a request that blocks can't be cancelled and would hold up the timeout.
            val request = scope.async { runCatching { freshUrl() } }
            val url = withTimeoutOrNull(FRESH_URL_LIMIT_MS) { request.await() } ?: Result.failure(AudiobookshelfApiException.TimedOut)
            if (!gens.isLatest(gen)) return@launch
            awaitingUrlGen = null
            mayReopenAfterSeek = false // a seek during the wait is part of this attempt
            url.onSuccess {
                onDemandStreamUrl = it
                openAudiobookMedia(gen)
            }.onFailure { fail(loadErrorMessage(it), paused = true) } // any failure, as iOS openingFailed (beads_adagio-klx7, bi6n)
        }
    }

    /** Opens the loaded book or episode file after [gen]'s stop, at the place and speed set by now. */
    private fun openAudiobookMedia(gen: Int) {
        val media = Media(libVLC, Uri.parse(onDemandStreamUrl))
        applyOnDemandOptions(media)
        if (onDemandStartPositionMs > 0) {
            media.addOption(":start-time=${onDemandStartPositionMs / 1000.0}")
        }
        val rate = onDemandRate
        // libVLC resets the rate on every media change: apply after play().
        openMedia(gen, media) { if (rate != 1.0f) it.rate = rate }
    }

    override fun retargetSleepTimer(chapterEnd: Double?) = sleepRunner.retargetChapter(chapterEnd)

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

    /** Whether the player's own time counts, see [hasLanded]. */
    private fun hasLanded(): Boolean {
        if (!hasReceivedPlayingEvent) return false
        if (!landed) landed = hasLanded((mediaStats()?.playedAbuffers ?: 0) - buffersAtStartPosition, playerTimeMs(), onDemandStartPositionMs)
        return landed
    }

    /** Current playback position in milliseconds (library scrubber; baw.3.6). */
    override fun currentPositionMs(): Long {
        if (isFindingNext()) return itemEndMs() ?: 0
        val source = _playbackSource.value
        val landed = hasLanded()
        val timeMs = playerTimeMs()
        if (isOnDemand(source) && landed && timeMs > 0) onDemandStartPositionMs = timeMs // should the player forget it
        return reportedPositionMs(source, landed, timeMs, pendingStartMs = focus.capture?.positionMs ?: onDemandStartPositionMs)
    }

    /**
     * Seeks the active library track to [positionMs], clamped into the track's
     * known duration (baw.3.6). Live radio never calls this — it is non-seekable
     * per [PlaybackContract].
     */
    override fun seekToPositionMs(positionMs: Long) {
        val durationMs = playerLengthMs() // -1 when unknown
        val target = clampSeekMs(positionMs, durationMs)
        DebugLogger.log("seekToPositionMs(): requested=$positionMs, clamped=$target, len=$durationMs", DebugLogger.Category.PLAYER)
        if (isFindingNext()) { // back into the ended item, instead of the next one
            awaitingNext = false
            if (_playbackState.value is PlaybackState.Buffering) return reopenOnDemand(_playbackSource.value, target, onDemandRate)
        }
        command { it.time = target }
        heldAtEnd = false
        focus.updatePosition(target)
        // Until it is heard from there, the seek is the new pending start —
        // reported position and any re-open honour it.
        onDemandStartPositionMs = target
        landed = false
        mayReopenAfterSeek = isStreamed()
        buffersAtStartPosition = if (hasReceivedPlayingEvent) mediaStats()?.playedAbuffers ?: 0 else 0
    }

    /**
     * [buffer] false pauses radio without a time-shift buffer, so the next play is live (sleep timer,
     * spec §5); on-demand ignores it.
     */
    fun pause(buffer: Boolean = true, outputGone: Boolean = false) {
        onHalt(outputGone)
        listenerPause = ++pauses
        lastCut?.reopenUntilMs = 0
        // A user pause during an interruption cancels the pending resume. After the sleep timer nothing
        // resumes by itself anyway, and the capture is the place for the next play.
        if (!focus.sleepHold) focus.cancel()
        cancelStartAfterCall()
        playsThroughCall = false
        if (castOwnsTransport) {
            listeningTimer.fold()
            castPaused = true
            castManager.pause()
            return
        }
        if (_playbackSource.value is PlaybackSource.Radio) {
            if (buffer) pauseRadio()
            else if (_playbackState.value !is PlaybackState.Idle) pauseRadioWithoutBuffer()
            return
        }
        if (awaitingNext && _playbackState.value is PlaybackState.Buffering) return holdAtEnd()
        if (playerIsPlaying()) {
            listeningTimer.fold()
            command { it.pause() }
        } else if (isOpeningOnDemand(_playbackSource.value, _playbackState.value, isPlaying = false, hasReceivedPlayingEvent)) {
            haltPlayer() // can't be paused reliably yet; play re-opens it at its pending start
            _playbackState.value = PlaybackState.Paused
        }
    }

    private val castOwnsTransport get() = PlaybackContract.castOwnsTransport(castManager.isCasting.value, _currentChannel.value != null)

    fun resume() = listenerPlays { resumeLoaded() }

    private inline fun listenerPlays(play: () -> Unit) {
        val wasPaused = listenerPause != 0
        listenerPause = 0 // and no choice: a book being opened still starts
        play()
        if (wasPaused) onListenerPlay?.invoke() // last: an item that had ended asks for the next one first
    }

    private fun resumeLoaded() {
        // Not even a headset's play, nor the next item after an end: nothing sounds in a call, and only a choice
        // starts after it (u3ey, 461t). Before the sleep hold goes: that keeps a focus regain from resuming.
        if (callHolds() && !castOwnsTransport) return DebugLogger.log("Resume blocked — in a call", DebugLogger.Category.AUDIO)
        focus.releaseSleepHold() // explicit user play from any surface (UI, session, notification, Auto)
        if (heldAtEnd) {
            heldAtEnd = false
            return onDemandEnded()
        }
        if (isFindingNext()) return onDemandEnded() // never the ended item again
        val channel = _currentChannel.value
        val route = PlaybackContract.resumeRoute(
            _playbackState.value, _playbackSource.value, castManager.isCasting.value,
            hasChannel = channel != null, hasFocusCapture = focus.capture != null,
            hasReceivedPlayingEvent = hasReceivedPlayingEvent,
        )
        if (route == ResumeRoute.CastPlay) {
            // Live, not from where the receiver paused: there is no buffer while casting (E16).
            castPaused = false
            channel?.let { castManager.loadMedia(it, liveStreamUrl(it)) }
            return
        }
        val focusResult = audioManager.requestAudioFocus(audioFocusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            DebugLogger.log("Resume blocked — audio focus denied (another app has focus)", DebugLogger.Category.AUDIO)
            return
        }
        cancelStartAfterCall() // it starts now, not again after a call
        when (route) {
            // User play during an interruption: same restore as a focus regain, so
            // a dead paused on-demand stream is re-opened instead of auto-advancing.
            ResumeRoute.FocusPlan ->
                focus.take(_playbackSource.value, restartAfterMs())?.let(::applyFocusResumePlan)
            // N-1: opening capture cancelled by a user pause left the player stopped.
            // S-B: Error/Idle on-demand — re-open at the failure point, not the dead media's :start-time.
            ResumeRoute.Reopen -> {
                allowReopen()
                reopenOnDemand(_playbackSource.value, onDemandStartPositionMs, onDemandRate)
            }
            ResumeRoute.PlayChannel -> channel?.let { notChosen { play(it) } }
            ResumeRoute.Radio -> resumeRadio()
            ResumeRoute.Ignore -> Unit
            ResumeRoute.CastPlay, ResumeRoute.ResumeLocal -> {
                // The server may have closed the connection; playing on would reach its end and skip to the next item.
                // Without a network, what is buffered is all there is.
                if (isOnDemand(_playbackSource.value) && _playbackState.value is PlaybackState.Paused &&
                    isStreamed() && connectivityManager.activeNetwork != null &&
                    SystemClock.elapsedRealtime() - onDemandPausedAtMs > SERVER_IDLE_MS
                ) return reopenOnDemand(_playbackSource.value, currentPositionMs(), onDemandRate)
                listeningTimer.start()
                command { it.play() }
            }
        }
    }

    fun seekToLive() {
        val channel = _currentChannel.value ?: return
        listenerChoices++
        DebugLogger.log("seekToLive(): restarting stream at live edge", DebugLogger.Category.TIMESHIFT)
        // As resume(): during a call, keep the buffer rather than give it up for nothing.
        if (!castManager.isCasting.value &&
            (callHolds() || audioManager.requestAudioFocus(audioFocusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        ) return
        playFromLive(channel)
        _timeShiftEvents.tryEmit(TimeShiftEvent.JumpedToLive)
    }

    /** [fromApp]: the app's own button, which alone plays during a call (beads_adagio-461t). Never a headset or the car. */
    fun togglePlayPause(fromApp: Boolean = false) {
        val source = _playbackSource.value
        val action = PlaybackContract.toggleAction(_playbackState.value, source)
        // Only once Android lets it play: a carrier call refuses focus, and then nothing changes.
        if (fromApp && action != ToggleAction.Pause && callHolds() &&
            audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        ) {
            DebugLogger.log("Play in the app during a call: playing anyway", DebugLogger.Category.AUDIO)
            playsThroughCall = true
            watchCall() // which ends the override
        }
        when (action) {
            ToggleAction.Pause -> pause()
            ToggleAction.Resume -> resume()
            ToggleAction.PlayChannel -> _currentChannel.value?.let { listenerPlays { notChosen { play(it) } } }
            // Library/audiobook Error (Retry button) or Idle: resume() re-opens (S-B).
            ToggleAction.ReopenOnDemand -> resume()
        }
    }

    override fun stop() {
        onHalt(false)
        listenerChoices++
        listenerPause = 0
        lastCut = null
        DebugLogger.log("stop(): channelId=${_currentChannel.value?.id}", DebugLogger.Category.PLAYER)
        pendingPlayJob?.cancel()
        retryJob?.cancel()
        stablePlaybackJob?.cancel()
        rejoiningChannelId = null
        connect.retries = 0
        hasReceivedPlayingEvent = false
        lastTeardownTime = System.currentTimeMillis()
        _currentChannel.value = null  // Clear before stop so async events are ignored
        _streamTitle.value = null
        lastStreamTitle = null
        _playbackSource.value = null
        stopPlayer()
        endCapture() // after the stop: this waits for our connection
        startAfterCall = false
        playsThroughCall = false
        callWatch?.cancel() // nothing is left to start or keep
        dropSetAside()
        stopBitratePolling()
        _playbackState.value = PlaybackState.Idle
        // After Idle, which ends a fade: a stopped receiver has no stream to give its volume back to.
        if (castManager.isCasting.value) castManager.stop()
        _bitrateKbps.value = 0f
        _streamStartedAt.value = null
        listeningTimer.reset()
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        resetFocus()
    }

    /** The last station, for next and previous after Stop, as on iOS (parity-t68.58). */
    private var lastChannel: Channel? = null

    private fun skipFrom(): Channel? = _currentChannel.value ?: lastChannel.takeIf { _playbackSource.value == null }

    /** Wraps from the last channel to the first, as on iOS (parity-t68.41). */
    fun playNext() {
        val current = skipFrom() ?: return
        val channelList = _channelList.value
        val index = channelList.indexOfFirst { it.id == current.id }
        DebugLogger.log("playNext(): currentId=${current.id}, index=$index, listSize=${channelList.size}", DebugLogger.Category.PLAYER)
        if (index >= 0) {
            play(channelList[(index + 1) % channelList.size])
        }
    }

    /** Wraps from the first channel to the last. */
    fun playPrevious() {
        val current = skipFrom() ?: return
        val channelList = _channelList.value
        val index = channelList.indexOfFirst { it.id == current.id }
        DebugLogger.log("playPrevious(): currentId=${current.id}, index=$index, listSize=${channelList.size}", DebugLogger.Category.PLAYER)
        if (index >= 0) {
            play(channelList[(index - 1 + channelList.size) % channelList.size])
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
    internal fun testMediaStats(): IMedia.Stats? = mediaStats()

    private fun mediaStats(): IMedia.Stats? = mediaPlayer.media?.let { try { it.stats } finally { it.release() } }

    /** dr2 test hook: SPU tracks on the current input (non-zero iff a subtitle file was opened). */
    // Runs on the test thread, racy by design, polled by tests: never copy this into production.
    @VisibleForTesting
    internal fun testSpuTracksCount(): Int = if (gens.isStale) 0 else mediaPlayer.spuTracksCount

    /** Whether the VLC player is currently playing audio. */
    val isPlaying: Boolean get() = playerIsPlaying()

    /** ir7.17: see [VlcPlayerThread.stop]. Returns the generation for [openMedia]. */
    private fun stopPlayer(rethrow: Boolean = true, afterStop: () -> Unit = {}): Int {
        heldAtEnd = false
        val old = pipe.also { pipe = null }
        return playerThread.stop(mediaPlayer, rethrow) {
            old?.readEnd?.close() // unblocks the feeder; not earlier, or libVLC could open a reused descriptor
            afterStop()
        }
    }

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
            listeningTimer.reset()
        } else {
            listeningTimer.fold()
        }
    }

    fun release() {
        sleepRunner.onSource(null)
        stopBitratePolling()
        listeningTimer.reset()
        try { connectivityManager.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        try { context.unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        scope.cancel()
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        val player = mediaPlayer
        val lib = libVLC
        player.setEventListener(null)
        // scope is cancelled, so this boundary never lands: stays stale, reads never touch the released player.
        stopPlayer { player.release(); lib.release() }
        endCapture() // after the stop: this waits for our connection
        dropSetAside()
        playerThread.shutdown()
        _playbackState.value = PlaybackState.Idle
        _bitrateKbps.value = 0f
    }
}

/**
 * Registers the wifi<->mobile reconnect trigger (beads_adagio-ir7.4, port of
 * iOS aqz.5). [onChanged]: the phone uses another network than before, or has one again.
 */
internal fun registerReconnectOnNetwork(
    connectivityManager: ConnectivityManager,
    onChanged: () -> Unit,
): ConnectivityManager.NetworkCallback {
    val callback = object : ConnectivityManager.NetworkCallback() {
        // Android starts by reporting the one in use.
        private var current: Network? = connectivityManager.activeNetwork
        override fun onAvailable(network: Network) {
            if (network == current) return
            current = network
            onChanged()
        }
        override fun onLost(network: Network) { current = null }
    }
    try {
        connectivityManager.registerDefaultNetworkCallback(callback)
    } catch (e: Exception) {
        DebugLogger.log("Failed to register network callback — ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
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
                DebugLogger.log("vlc-player $what failed: ${DebugLogger.stackForLog(t)}", DebugLogger.Category.PLAYER)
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

/** What a choice held by a call shows where a paused message goes (beads_adagio-461t). */
internal const val STARTS_AFTER_CALL = "Starts after your call"
