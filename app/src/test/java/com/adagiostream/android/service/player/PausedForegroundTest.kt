package com.adagiostream.android.service.player

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.os.Looper
import io.mockk.mockk
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.util.concurrent.CountDownLatch

/**
 * beads_adagio-6ir: the production [AudioPlaybackService], through Media3, keeps the foreground for a
 * paused buffer past Media3's own 10 min limit. Android's limits on it are not simulated.
 */
@RunWith(RobolectricTestRunner::class)
class PausedForegroundTest : FakeVlcTest() {
    private lateinit var service: ServiceController<AudioPlaybackService>
    private val sendArtwork = CountDownLatch(1)
    private val artwork = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sendArtwork.await()
                val png = Buffer().also { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it.outputStream()) }
                return MockResponse.Builder().body(png).build()
            }
        }
        start()
    }

    override fun createWrapper(): VLCPlayerWrapper {
        service = Robolectric.buildService(AudioPlaybackService::class.java).create()
        service.get().run { addSession(onGetSession(mockk(relaxed = true))!!) } // as a connecting controller does
        return service.get().vlcPlayerWrapper
    }

    override fun tearDown() {
        sendArtwork.countDown()
        service.destroy()
        super.tearDown()
        artwork.close()
    }

    private val notification: Notification?
        get() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.lastOrNull()
    private val isForeground get() = shadowOf(service.get()).let { it.lastForegroundNotification != null && !it.isForegroundStopped }

    private fun pausePastMedia3sLimit() {
        playLive(station.copy(logoURL = artwork.url("/logo.png").toString()))
        await("foreground") { isForeground }
        pauseAndCapture(5)
        advance(11 * 60_000)
    }

    @Test
    fun `a paused buffer stays in the foreground past 10 min, until it is discarded`() {
        pausePastMedia3sLimit()
        assertTrue(isForeground)
        wrapper.pause(buffer = false)
        await("foreground ends") { !isForeground }
    }

    @Test
    fun `artwork arriving late doesn't end the foreground`() {
        pausePastMedia3sLimit()
        assertNull(notification!!.getLargeIcon())
        sendArtwork.countDown()
        // Checked after every task: a later update would bring it back here, but Android 12+ refuses
        // that from the background.
        val deadline = System.nanoTime() + 10_000_000_000
        while (notification?.getLargeIcon() == null) {
            check(System.nanoTime() < deadline) { "no artwork" }
            Thread.sleep(5)
            shadowOf(Looper.getMainLooper()).runOneTask()
            assertTrue(isForeground)
        }
        advance(1_000)
        assertTrue(isForeground)
    }
}
