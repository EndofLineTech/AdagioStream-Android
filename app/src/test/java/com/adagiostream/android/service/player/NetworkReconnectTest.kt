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
 *  - onAvailable forwards to the reconnect lambda.
 *
 * NOT covered: the wrapper's one-line call site in VLCPlayerWrapper init
 * (`networkCallback = registerReconnectOnNetwork(...)`). The wrapper needs
 * native libVLC, so that line is covered only by review.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkReconnectTest {

    @Test
    fun `network available invokes the reconnect path via the registered callback`() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var reconnects = 0

        val callback = registerReconnectOnNetwork(cm) { reconnects++ }

        val registered = shadowOf(cm).networkCallbacks
        assertEquals("Callback must be registered with ConnectivityManager", setOf(callback), registered)
        registered.single().onAvailable(ShadowNetwork.newInstance(1))
        assertEquals("onAvailable must forward to the reconnect path", 1, reconnects)
    }

    @Test
    fun `reconnects only from Error when not switching or casting`() {
        val error = PlaybackState.Error("dropped")
        assertTrue(PlaybackContract.shouldReconnectOnNetwork(error, switching = false, casting = false))
        assertFalse(PlaybackContract.shouldReconnectOnNetwork(error, switching = true, casting = false))
        assertFalse(PlaybackContract.shouldReconnectOnNetwork(error, switching = false, casting = true))
        listOf(PlaybackState.Idle, PlaybackState.Buffering, PlaybackState.Playing, PlaybackState.Paused, PlaybackState.CatchingUp)
            .forEach { assertFalse("$it", PlaybackContract.shouldReconnectOnNetwork(it, switching = false, casting = false)) }
    }
}
