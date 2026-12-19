package com.adagiostream.android.service.player

import android.content.Context
import android.net.ConnectivityManager
import com.adagiostream.android.model.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

/**
 * beads_adagio-ir7.4 (port of iOS aqz.5): a network change must actually reach
 * the reconnect path. This test guards two things:
 *  - registerReconnectOnNetwork registers the network callback;
 *  - another default network reaches the reconnect lambda.
 *
 * NOT covered: the wrapper's one-line call site in VLCPlayerWrapper init
 * (`networkCallback = registerReconnectOnNetwork(...)`). The wrapper needs
 * native libVLC, so that line is covered only by review.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkReconnectTest {

    private val cm = RuntimeEnvironment.getApplication().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var reconnects = 0

    @Test
    fun `only another default network counts, not the one in use at the start`() {
        val wifi = cm.activeNetwork!!
        val cellular = ShadowNetwork.newInstance(1_000)
        val callback = registerReconnectOnNetwork(cm) { reconnects++ }
        assertEquals("Callback must be registered with ConnectivityManager", setOf(callback), shadowOf(cm).networkCallbacks)

        callback.onAvailable(wifi) // Android reports the current one first
        assertEquals(0, reconnects)
        callback.onAvailable(cellular)
        assertEquals(1, reconnects)
        callback.onAvailable(cellular)
        assertEquals(1, reconnects)
    }

    @Test
    fun `a network that was lost counts again when it is back`() {
        val wifi = cm.activeNetwork!!
        val callback = registerReconnectOnNetwork(cm) { reconnects++ }
        callback.onAvailable(wifi)
        callback.onLost(wifi)
        assertEquals(0, reconnects)
        callback.onAvailable(wifi)
        assertEquals(1, reconnects)
    }

    @Test
    fun `offline at the start, the first network counts`() {
        shadowOf(cm).setDefaultNetworkActive(false)
        shadowOf(cm).setActiveNetworkInfo(null)
        registerReconnectOnNetwork(cm) { reconnects++ }.onAvailable(ShadowNetwork.newInstance(1))
        assertEquals(1, reconnects)
    }

    @Test
    fun `reconnects a station that plays live, connects or failed, unless casting`() {
        val error = PlaybackState.Error("dropped")
        for (state in listOf(error, PlaybackState.Buffering, PlaybackState.Playing)) {
            assertTrue("$state", PlaybackContract.shouldReconnectOnNetwork(state, casting = false))
            assertFalse("$state", PlaybackContract.shouldReconnectOnNetwork(state, casting = true))
        }
        for (state in listOf(PlaybackState.Idle, PlaybackState.Paused, PlaybackState.CatchingUp)) {
            assertFalse("$state", PlaybackContract.shouldReconnectOnNetwork(state, casting = false))
        }
    }
}
