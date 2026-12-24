package com.adagiostream.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.MainActivity
import com.adagiostream.android.R
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.AudioPlaybackService
import com.adagiostream.android.service.player.PlaybackContract
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.ui.components.onDemandMiniPlayerLines
import com.adagiostream.android.util.DebugLogger
import kotlin.coroutines.cancellation.CancellationException

class NowPlayingWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val PREFS_NAME = "widget_prefs"
        private const val KEY_CHANNEL = "channel_name"
        private const val KEY_STATUS = "status"
        private const val KEY_IS_PLAYING = "is_playing"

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
