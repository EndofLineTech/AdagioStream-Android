package com.adagiostream.android.service.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android Auto's connection, read through the public protocol behind androidx.car.app's CarConnection.
 * Session disconnects can't be used: Media3 also times out idle controllers that are still there.
 *
 * Not part of the service, which Android Auto can end and start again within one drive. Main only.
 */
@Singleton
class CarConnection @Inject constructor(@ApplicationContext private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @VisibleForTesting internal var io: CoroutineDispatcher = Dispatchers.IO

    var isConnected = false
        private set
    /** This connection's one attempt to resume has been made. */
    private var hasTriedResume = false
    private var triedByEarlierService = false
    private var onChecked: ((left: Boolean) -> Unit)? = null

    init {
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = check(isNews = true)
            },
            IntentFilter(UPDATED), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    /** [onChecked] is the running service's, until it [detach]es. */
    fun attach(onChecked: (left: Boolean) -> Unit) {
        this.onChecked = onChecked
        check()
    }

    fun detach() {
        onChecked = null
        isConnected = false // the next service's first check is no leave: the car may have gone unseen meanwhile
        triedByEarlierService = hasTriedResume
    }

    /** Whether this connection may resume something now: only once. */
    fun tryResume(): Boolean {
        if (!isConnected || hasTriedResume) return false
        hasTriedResume = true
        triedByEarlierService = false
        return true
    }

    /**
     * [isNews]: Android Auto says that it changed. Without a running service, Android 14 and later may deliver
     * that only once there is one again. The car can have been left and entered by then, and reads as connected.
     */
    private fun check(isNews: Boolean = false) {
        scope.launch {
            // Unread is no news: a failed read mid-drive must not stop playback. Before any read, not connected.
            val connected = withContext(io) {
                runCatching {
                    context.contentResolver.query(URI, arrayOf(STATE), null, null, null)?.use {
                        it.moveToFirst() && it.getInt(0) != 0
                    }
                }.getOrNull()
            } ?: return@launch
            val left = isConnected && !connected
            isConnected = connected
            if (!connected || isNews && triedByEarlierService) {
                hasTriedResume = false
                triedByEarlierService = false
            }
            onChecked?.invoke(left)
        }
    }

    private companion object {
        const val UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
        const val STATE = "CarConnectionState"
        val URI: Uri = Uri.parse("content://androidx.car.app.connection")
    }
}
