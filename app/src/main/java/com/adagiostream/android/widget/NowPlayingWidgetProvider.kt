package com.adagiostream.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.KeyEvent
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.MainActivity
import com.adagiostream.android.R
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.AudioPlaybackService
import com.adagiostream.android.service.player.CoverProvider
import com.adagiostream.android.service.player.PlaybackContract
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.ui.components.onDemandMiniPlayerLines
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

class NowPlayingWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val PREFS_NAME = "widget_prefs"
        private const val KEY_CHANNEL = "channel_name"
        private const val KEY_STATUS = "status"
        private const val KEY_IS_PLAYING = "is_playing"

        /** The picture shown, already at the widget's size; null shows the app icon. Not kept past the process. */
        @Volatile
        private var artwork: Bitmap? = null

        /** Shows [bitmap] (from [loadWidgetArtwork]), or the app icon for null (parity-t68.26). */
        fun updateArtwork(context: Context, bitmap: Bitmap?) = guarded {
            artwork = bitmap
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            updateWidget(context, prefs.getString(KEY_CHANNEL, null), prefs.getString(KEY_STATUS, null), prefs.getBoolean(KEY_IS_PLAYING, false))
        }

        /** The button shows and says what a tap does, as the app's does: Pause while connecting too (sb7a). */
        fun updateWidget(context: Context, channelName: String?, status: String?, state: PlaybackState) =
            updateWidget(context, channelName, status, PlaybackContract.buttonPauses(state))

        fun updateWidget(
            context: Context,
            channelName: String?,
            status: String?,
            isPlaying: Boolean,
        ) = guarded {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_CHANNEL, channelName)
                .putString(KEY_STATUS, status)
                .putBoolean(KEY_IS_PLAYING, isPlaying)
                .apply()

            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, NowPlayingWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                val views = buildRemoteViews(context, channelName, status, isPlaying)
                manager.updateAppWidget(ids, views)
            }
        }

        /**
         * The stored channel name, when [renamed] (old name to new) renames it, gets its new name, on screen too: an
         * entry name that held its login (beads_adagio-uhoy). False when the new name could not be stored: the caller
         * then keeps the old names, so its next read renames again (zxbu).
         */
        fun renameChannel(context: Context, renamed: Map<String, String>): Boolean = guarded {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val name = renamed[prefs.getString(KEY_CHANNEL, null)] ?: return@guarded true
            if (!prefs.edit().putString(KEY_CHANNEL, name).commit()) return@guarded false
            updateWidget(context, name, prefs.getString(KEY_STATUS, null), prefs.getBoolean(KEY_IS_PLAYING, false))
            true
        } ?: false

        /** Debug builds rethrow in [guarded], so a bug of ours shows (zxbu). Visible for testing a release build. */
        @VisibleForTesting
        internal var rethrow = BuildConfig.DEBUG

        /**
         * The widget is never worth a crash in a release build (beads_adagio-km0z): AppWidgetManager or PendingIntent
         * throw while the system shuts down, say, and its callers are the playlist load at launch, the playback
         * service and the widget broadcast. Null on a failure, whose exception type alone is logged.
         */
        private inline fun <T> guarded(block: () -> T): T? =
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                if (rethrow) throw e
                DebugLogger.log("Widget update failed: ${e.javaClass.simpleName}", DebugLogger.Category.GENERAL)
                null
            }

        private fun buildRemoteViews(
            context: Context,
            channelName: String?,
            status: String?,
            isPlaying: Boolean,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_now_playing)

            views.setTextViewText(R.id.widget_channel_name, channelName ?: "Not Playing")
            views.setTextViewText(R.id.widget_status, status ?: "")
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            )
            views.setContentDescription(R.id.widget_play_pause, if (isPlaying) "Pause" else "Play")
            artwork?.let { views.setImageViewBitmap(R.id.widget_artwork, it) }
                ?: views.setImageViewResource(R.id.widget_artwork, R.mipmap.ic_launcher)

            // Tap widget body -> open app
            val openIntent = Intent(context, MainActivity::class.java)
            val openPending = PendingIntent.getActivity(
                context, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_channel_name, openPending)
            views.setOnClickPendingIntent(R.id.widget_artwork, openPending)

            // Tap play/pause -> toggle. Send a media-button intent straight to the
            // playback service (same mechanism headset/Bluetooth buttons use); Media3's
            // MediaSessionService.onStartCommand() dispatches it to the session's player.
            // getForegroundService starts the service if the app process is dead.
            val togglePending = PendingIntent.getForegroundService(
                context, 1, buildToggleIntent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_play_pause, togglePending)

            return views
        }

        /** Visible for testing: the media-button intent used to toggle play/pause. */
        internal fun buildToggleIntent(context: Context): Intent {
            return Intent(Intent.ACTION_MEDIA_BUTTON, null, context, AudioPlaybackService::class.java).apply {
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        guarded {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val channelName = prefs.getString(KEY_CHANNEL, null)
            val status = prefs.getString(KEY_STATUS, null)
            val isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false)
            val views = buildRemoteViews(context, channelName, status, isPlaying)
            appWidgetManager.updateAppWidget(appWidgetIds, views)
        }
    }
}

/**
 * The widget's first line: the channel, or the track, chapter or episode title as in the mini player
 * (parity-t68.33). Null shows Not Playing: a finished queue stays the source while the player is idle.
 */
internal fun widgetTitle(channel: Channel?, source: PlaybackSource?, state: PlaybackState): String? =
    channel?.name ?: source?.takeIf { state !is PlaybackState.Idle }?.let { onDemandMiniPlayerLines(it, state)?.title }

/**
 * The widget's picture (parity-t68.26, iOS widget spec Q1): the channel's logo, never a song's cover on the radio, as
 * the widget names the station; else the book's, episode's or song's cover ([songCover]). Null shows the app icon.
 */
internal fun widgetArtworkUrl(channel: Channel?, source: PlaybackSource?, state: PlaybackState, songCover: String?): String? {
    if (channel != null) return channel.logoURL
    return when (val playing = source?.takeIf { state !is PlaybackState.Idle }) {
        is PlaybackSource.Audiobook -> playing.coverUrl
        is PlaybackSource.Library -> songCover
        else -> null
    }
}

/**
 * Shows the picture of each new [urls] address: the app icon at once, then the loaded picture, if the address is
 * still current. A load that failed is tried again, once, each time [playing] next turns true, as iOS fetches again
 * at its next update. Runs until [urls] ends or the caller is cancelled.
 */
internal suspend fun widgetArtworkUpdates(
    urls: Flow<String?>,
    playing: Flow<Boolean>,
    load: suspend (String) -> Bitmap?,
    show: (Bitmap?) -> Unit,
) = coroutineScope {
    var current: String? = null
    var failed = false
    var loading: Job? = null
    fun fetch(url: String) {
        loading?.cancel()
        failed = false
        loading = launch {
            val bitmap = load(url)
            if (url != current) return@launch // an old source's late picture
            if (bitmap == null) failed = true else show(bitmap)
        }
    }
    val retries = launch {
        playing.distinctUntilChanged().filter { it }.collect { current?.takeIf { failed }?.let(::fetch) }
    }
    urls.distinctUntilChanged().collect { url ->
        current = url
        loading?.cancel()
        failed = false
        show(null)
        url?.let(::fetch)
    }
    retries.cancel()
}

/** The artwork view is 48dp square (widget_now_playing.xml). */
private const val ARTWORK_DP = 48

/** 48dp on the densest screens (xxxhdpi): about 150 KB, far under the binder limit an update must fit in. */
private const val MAX_ARTWORK_PX = 192

/**
 * [url]'s picture at the widget's size, or null when it can't be loaded. It goes through [CoverProvider], as the
 * notification's does, so no address with a login reaches a loader or a log. At most [MAX_ARTWORK_PX] square.
 */
internal suspend fun loadWidgetArtwork(context: Context, url: String): Bitmap? {
    val uri = CoverProvider.uriFor(url) ?: return null
    val px = Math.round(ARTWORK_DP * context.resources.displayMetrics.density).coerceIn(1, MAX_ARTWORK_PX)
    val request = ImageRequest.Builder(context).data(uri).size(px).precision(Precision.EXACT)
        .allowHardware(false) // RemoteViews sends the pixels to the launcher
        .build()
    val bitmap = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap() ?: return null
    return scaledDown(bitmap, px)
}

/** [bitmap] with its longer side at most [px]: the size check, whatever the loader returned. */
@VisibleForTesting
internal fun scaledDown(bitmap: Bitmap, px: Int): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= px) return bitmap
    return Bitmap.createScaledBitmap(
        bitmap,
        maxOf(1, bitmap.width * px / longest),
        maxOf(1, bitmap.height * px / longest),
        true,
    )
}
