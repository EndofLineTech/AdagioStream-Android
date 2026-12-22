package com.adagiostream.android.service.player

import android.os.Bundle
import androidx.media3.session.MediaSession
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-kid0: who may connect to the playback service (browse the library, control playback). */
@RunWith(RobolectricTestRunner::class)
class MediaCallersTest {

    private fun caller(pkg: String, trusted: Boolean = false) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, 10_123, 1, 1, trusted, Bundle.EMPTY, true)

    @Test
    fun `the app itself, System UI, Bluetooth and notification-access apps are trusted by Android and may connect`() {
        assertTrue(mayConnect(caller("com.adagiostream.android", trusted = true)))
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
        ).forEach { assertTrue(it, mayConnect(caller(it))) }
    }

    @Test
    fun `system media controls of Android 8, which Media3 can't name, may connect`() {
        assertTrue(mayConnect(caller(MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME)))
    }

    @Test
    fun `any other app may not`() {
        assertFalse(mayConnect(caller("com.example.snoop")))
        assertFalse(mayConnect(caller("com.google.android.projection.gearhead.fake")))
    }

    @Test
    fun `another app is refused before anything is read or played`() {
        val callback = AudioPlaybackService().LibraryCallback()
        // The service's players are not set up here: a refusal that reached them would crash.
        val result = callback.onConnect(mockk<MediaSession>(relaxed = true), caller("com.example.snoop"))
        assertFalse(result.isAccepted)
    }
}
