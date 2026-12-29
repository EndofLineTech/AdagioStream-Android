package com.adagiostream.android.service.player

import android.content.Context
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class CastManager(private val context: Context) {

    private val _isCasting = MutableStateFlow(false)
    val isCasting: StateFlow<Boolean> = _isCasting.asStateFlow()

    private val _castDeviceName = MutableStateFlow<String?>(null)
    val castDeviceName: StateFlow<String?> = _castDeviceName.asStateFlow()

    private val _remotePlaybackState = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val remotePlaybackState: StateFlow<PlaybackState> = _remotePlaybackState.asStateFlow()

    private var castContext: CastContext? = null
    private var sessionManager: SessionManager? = null
    private var remoteMediaClient: RemoteMediaClient? = null

    var onCastSessionStarted: (() -> Unit)? = null
    /** The SDK brought back a session that dropped (e.g. a Wi-Fi blip), not one the listener started. */
    var onCastSessionResumed: (() -> Unit)? = null
    var onCastSessionEnded: (() -> Unit)? = null

    private val remoteMediaClientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val client = remoteMediaClient ?: return
            val playerState = client.playerState
            if (pauseOnStatus && client.mediaStatus != null) {
                pauseOnStatus = false
                if (playerState == MediaStatus.PLAYER_STATE_PLAYING || playerState == MediaStatus.PLAYER_STATE_BUFFERING) {
                    DebugLogger.log("Cast: resumed session playing, pausing it again", DebugLogger.Category.PLAYER)
                    return pause()
                }
            }
            val newState = when (playerState) {
                MediaStatus.PLAYER_STATE_BUFFERING -> PlaybackState.Buffering
                MediaStatus.PLAYER_STATE_PLAYING -> PlaybackState.Playing
                MediaStatus.PLAYER_STATE_PAUSED -> PlaybackState.Paused
                MediaStatus.PLAYER_STATE_IDLE -> {
                    val idleReason = client.idleReason
                    if (idleReason == MediaStatus.IDLE_REASON_ERROR) {
                        PlaybackState.Error("Cast playback error")
                    } else {
                        PlaybackState.Idle
                    }
                }
                else -> PlaybackState.Idle
            }
            DebugLogger.log("Cast remote state: ${newState::class.simpleName}", DebugLogger.Category.PLAYER)
            _remotePlaybackState.value = newState
        }
    }

    internal val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            DebugLogger.log("Cast session start failed: $error", DebugLogger.Category.PLAYER)
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            DebugLogger.log("Cast session started", DebugLogger.Category.PLAYER)
            attach(session)
            _isCasting.value = true
            _castDeviceName.value = session.castDevice?.friendlyName
            onCastSessionStarted?.invoke()
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            DebugLogger.log("Cast session resumed", DebugLogger.Category.PLAYER)
            attach(session)
            _isCasting.value = true
            _castDeviceName.value = session.castDevice?.friendlyName
            onCastSessionResumed?.invoke()
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionEnded(session: CastSession, error: Int) {
            DebugLogger.log("Cast session ended", DebugLogger.Category.PLAYER)
            remoteMediaClient?.unregisterCallback(remoteMediaClientCallback)
            remoteMediaClient = null
            pauseOnStatus = false
            _isCasting.value = false
            _castDeviceName.value = null
            _remotePlaybackState.value = PlaybackState.Idle
            onCastSessionEnded?.invoke()
        }
    }

    /** Once per client: the SDK may hand over the same one again, and a second registration fires twice. */
    private fun attach(session: CastSession) {
        remoteMediaClient?.unregisterCallback(remoteMediaClientCallback)
        remoteMediaClient = session.remoteMediaClient?.also { it.registerCallback(remoteMediaClientCallback) }
    }

    fun initialize() {
        try {
            DebugLogger.log("CastManager: initializing...", DebugLogger.Category.PLAYER)
            castContext = CastContext.getSharedInstance(context)
            sessionManager = castContext?.sessionManager?.also {
                it.addSessionManagerListener(sessionManagerListener, CastSession::class.java)
            }
            DebugLogger.log("CastManager initialized successfully", DebugLogger.Category.PLAYER)
        } catch (e: Exception) {
            DebugLogger.log("Cast unavailable: ${e::class.simpleName}", DebugLogger.Category.PLAYER)
        }
    }

    /** [streamUrl]: the resolved stream (beads_adagio-4f3), see [PlaybackContract.liveStreamUrl]. */
    fun loadMedia(channel: Channel, streamUrl: String, trackMetadata: TrackMetadata? = null) {
        pauseOnStatus = false
        val client = remoteMediaClient
        if (client == null) {
            DebugLogger.log("Cast: loadMedia failed — no RemoteMediaClient", DebugLogger.Category.PLAYER)
            _remotePlaybackState.value = PlaybackState.Error("Cast not connected")
            return
        }

        try {
            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(MediaMetadata.KEY_TITLE, trackMetadata?.title ?: channel.name)
                putString(MediaMetadata.KEY_ARTIST, trackMetadata?.artist ?: channel.group)
                castImageUrl(channel, trackMetadata)?.let { addImage(WebImage(android.net.Uri.parse(it))) }
            }

            val mediaInfo = MediaInfo.Builder(streamUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
                .setContentType("audio/*")
                .setMetadata(metadata)
                .build()

            val loadRequest = MediaLoadRequestData.Builder()
                .setMediaInfo(mediaInfo)
                .setAutoplay(true)
                .build()

            client.load(loadRequest)
            DebugLogger.log("Cast: loading channel id=${channel.id}", DebugLogger.Category.PLAYER)
        } catch (e: Exception) {
            DebugLogger.log("Cast: loadMedia error — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
            _remotePlaybackState.value = PlaybackState.Error(castErrorMessage(e))
        }
    }

    fun pause() {
        try {
            remoteMediaClient?.pause()
        } catch (e: Exception) {
            DebugLogger.log("Cast: pause() error — ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
        }
    }

    /** The stream's own volume, 0..1, for the sleep timer's fade. The device keeps the volume its owner set. */
    fun setStreamVolume(volume: Double) {
        try {
            remoteMediaClient?.setStreamVolume(volume)
        } catch (e: Exception) {
            DebugLogger.log("Cast: setStreamVolume() error — ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
        }
    }

    /** The volume the listener has set on the Cast device. */
    fun deviceVolume(): Double = try {
        sessionManager?.currentCastSession?.volume ?: 0.0
    } catch (e: IllegalStateException) {
        0.0
    }

    /**
     * Pause the receiver once a resumed session's first status is in: until then its new client has no media
     * session, and a pause fails quietly (v41, 81t). A playing first status is not passed on, so the app's paused
     * state holds until the receiver's answer.
     */
    fun pauseOnFirstStatus() {
        pauseOnStatus = true
        try {
            remoteMediaClient?.requestStatus() // the status it waits for
        } catch (e: Exception) {
            DebugLogger.log("Cast: requestStatus() error — ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
        }
    }
    private var pauseOnStatus = false

    fun stop() {
        try {
            remoteMediaClient?.stop()
        } catch (e: Exception) {
            DebugLogger.log("Cast: stop() error — ${e.javaClass.simpleName}", DebugLogger.Category.PLAYER)
        }
        _remotePlaybackState.value = PlaybackState.Idle
    }

    fun updateMetadata(channel: Channel, trackMetadata: TrackMetadata? = null) {
        val client = remoteMediaClient ?: return
        if (client.mediaInfo == null) return

        try {
            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(MediaMetadata.KEY_TITLE, trackMetadata?.title ?: channel.name)
                putString(MediaMetadata.KEY_ARTIST, trackMetadata?.artist ?: channel.group)
                castImageUrl(channel, trackMetadata)?.let { addImage(WebImage(android.net.Uri.parse(it))) }
            }

            val updatedMediaInfo = MediaInfo.Builder(channel.streamURL)
                .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
                .setContentType("audio/*")
                .setMetadata(metadata)
                .build()

            val loadRequest = MediaLoadRequestData.Builder()
                .setMediaInfo(updatedMediaInfo)
                .setAutoplay(true)
                .build()

            client.load(loadRequest)
        } catch (e: Exception) {
            DebugLogger.log("Cast: updateMetadata error — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
        }
    }
}

/**
 * The receiver loads the picture itself, and this phone's system and other Cast senders see its address. So never
 * one with a login: then the next one, or none (beads_adagio-b1va).
 */
internal fun castImageUrl(channel: Channel, trackMetadata: TrackMetadata?): String? =
    listOfNotNull(trackMetadata?.albumArtURL, channel.logoURL).firstOrNull { UrlSanitizer.redact(it) == it }

/** User-visible Cast load error. The exception text can embed the credentialed stream URL. */
internal fun castErrorMessage(e: Throwable): String = "Cast error: ${UrlSanitizer.redact(e.message ?: e.javaClass.simpleName)}"
