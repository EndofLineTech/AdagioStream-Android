package com.adagiostream.android.service.player

import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.model.CustomPlaylist
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.PlaybackState
import io.mockk.mockk
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * paused buffer past Media3's own 10 min limit, and the buffer itself when the car chooses its station
 * again. Android's limits on it are not simulated.
 */
@RunWith(RobolectricTestRunner::class)
class PausedForegroundTest : FakeVlcTest() {
    private lateinit var service: ServiceController<AudioPlaybackService>
    private lateinit var session: MediaSession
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
        session = service.get().run { onGetSession(mockk(relaxed = true))!!.also(::addSession) } // as a connecting controller does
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

    /** Android Auto's path: it sets the item it was given and plays, whatever is on already. */
    @Test
    fun `choosing the paused station in the car resumes from its saved audio`() {
        val playlists = service.get().customPlaylistManager
        val playlist = CustomPlaylist(name = "p").also { playlists.addPlaylist(it) }
        val group = CustomPlaylistGroup(name = "g").also { playlists.addGroup(it, playlist.id) }
        val inCar = CustomPlaylistEntry(id = "car", name = "a", streamURL = live.url)
        playlists.addEntry(inCar, group.id, playlist.id)
        val connecting = MediaController.Builder(context, session.token).buildAsync()
        await("connected") { connecting.isDone }
        val car = connecting.get()
        playLive()
        val choose = {
            car.setMediaItem(MediaItem.Builder().setMediaId(inCar.id).build())
            car.prepare()
            car.play()
            await("chosen") { wrapper.currentChannel.value?.id == inCar.id && state == PlaybackState.CatchingUp }
            advance(2_000) // the debounce of a restart
            assertEquals(PlaybackState.CatchingUp, state)
            assertNotNull(status)
            assertEquals(1, live.sockets.size)
        }
        pauseAndCapture(5)
        choose()
        choose() // behind live: nothing happens
        car.release()
    }

    @Test
    fun `the station list of another section reaches the session when its station is on already`() {
        playLive()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, session.player.mediaItemCount)
        wrapper.setChannelList(listOf(station, channel("n", live.url + "/n")))
        wrapper.play(station)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, session.player.mediaItemCount)
    }
}
