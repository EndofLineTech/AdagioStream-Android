package com.adagiostream.android.service.player

import android.os.Bundle
import androidx.media3.session.MediaSession
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** beads_adagio-kid0: who may connect to the playback service (browse the library, control playback). */
@RunWith(RobolectricTestRunner::class)
class MediaCallersTest {

    private val app = "com.adagiostream.android"

    private fun caller(pkg: String, trusted: Boolean = false, uid: Int = 10_123) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, uid, 1, 1, trusted, Bundle.EMPTY, true)

    private fun mayConnect(controller: MediaSession.ControllerInfo) = mayConnect(controller, app)

    @Test
    fun `the app itself, System UI, Bluetooth and notification-access apps are trusted by Android and may connect`() {
        assertTrue(mayConnect(caller(app, trusted = true)))
        assertTrue(mayConnect(caller("com.android.systemui", trusted = true)))
        assertTrue(mayConnect(caller("com.android.bluetooth", trusted = true)))
        assertTrue(mayConnect(caller("com.samsung.android.app.watchmanager", trusted = true)))
    }

    @Test
    fun `Android Auto, cars, Assistant and Wear OS may connect`() {
        listOf(
            "com.google.android.projection.gearhead",
            "com.google.android.carassistant",
            "com.android.car.media",
            "com.android.car.carlauncher",
            "com.google.android.googlequicksearchbox",
            "com.google.android.wearable.app",
            "com.google.android.apps.maps",
            "com.waze",
            "com.google.android.apps.bard",
        ).forEach { assertTrue(it, mayConnect(caller(it))) }
    }

    /** Android 8.1 names the widget's or a headset's play, with the service stopped, as this app with uid -1: not trusted. */
    @Test
    fun `the app's own media button play on Android 8 may connect`() {
        assertTrue(mayConnect(caller(app, trusted = false, uid = -1)))
    }

    /** Media3 uses this name only below Android 7, under minSdk 26. */
    @Test
    fun `the unnamed legacy controller is not let in by name`() {
        assertFalse(mayConnect(caller(MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME)))
    }

    @Test
    fun `any other app may not`() {
        assertFalse(mayConnect(caller("com.example.snoop")))
        assertFalse(mayConnect(caller("com.google.android.projection.gearhead.fake")))
    }

    @Test
    fun `another app is refused before anything is read or played`() {
        val callback = Robolectric.buildService(AudioPlaybackService::class.java).get().LibraryCallback()
        // The service's players are not set up here: a refusal that reached them would crash.
        val result = callback.onConnect(mockk<MediaSession>(relaxed = true), caller("com.example.snoop"))
        assertFalse(result.isAccepted)
    }
}
