package com.adagiostream.android.service.player

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.util.Collections

/**
 * End-to-end proof that a player from [VlcFactory] decodes the audio track of an
 * A/V file but never decodes a video frame (beads_adagio-ir7.10, port of iOS 29w).
 *
 * Fixture: 3 s 64x48 H.264 testsrc + 440 Hz AAC sine (~18 KB), generated with
 * `ffmpeg -f lavfi -i testsrc=duration=3:size=64x48:rate=10 -f lavfi -i sine=frequency=440:duration=3
 *  -c:v libx264 -pix_fmt yuv420p -c:a aac -b:a 32k -shortest -movflags +faststart`.
 *
 * `decodedVideo` is the signal. On libVLC 4 Android it only counts frames that
 * reach a vout, hence the offscreen surface below.
 * The media deliberately gets no `:no-video`, so the instance flags alone are tested.
 */
@RunWith(AndroidJUnit4::class)
class VlcAudioOnlyTest {

    @Test
    fun factoryPlayerDecodesAudioButNotVideo() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val fixture = File(instr.targetContext.cacheDir, "video-av-fixture.mp4")
        instr.context.assets.open("video-av-fixture.mp4").use { i -> fixture.outputStream().use { i.copyTo(it) } }

        // adummy discards samples, so the test never depends on the emulator's audio HAL.
        val libVLC = VlcFactory.libVLC(instr.targetContext, listOf("--aout=adummy"))
        val player = VlcFactory.mediaPlayer(libVLC)
        val events = Collections.synchronizedList(mutableListOf<String>())
        player.setEventListener { e ->
            val name = eventName(e.type)
            if (e.type != MediaPlayer.Event.TimeChanged && e.type != MediaPlayer.Event.PositionChanged &&
                events.lastOrNull() != name
            ) {
                events += name
            }
        }
        // A real (offscreen) surface, so a video output can open. Without one the
        // vout fails and MediaCodec's frames are dropped before decodedVideo counts
        // them, so the test would pass even with video decoding enabled.
        val surfaceTexture = SurfaceTexture(false).apply { setDefaultBufferSize(64, 48) }
        instr.runOnMainSync {
            player.vlcVout.setVideoSurface(surfaceTexture)
            player.vlcVout.setWindowSize(64, 48)
            player.vlcVout.attachViews()
        }
        val media = Media(libVLC, fixture.absolutePath)
        player.media = media

        var stats: IMedia.Stats? = null
        fun sample() { media.stats?.let { stats = it } } // null once the input is gone; keep the last
        fun pollUntil(timeoutMs: Long, done: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                sample()
                if (done()) return
                SystemClock.sleep(100)
            }
        }

        try {
            player.play()
            // iOS q4v: first decode occasionally took >8 s; wait generously, exit early.
            pollUntil(DECODE_DEADLINE_MS) { (stats?.decodedAudio ?: 0) > 0 }
            // Audio and video ES start together; 2 s past first audio is ample for a
            // video decoder to emit frames (fixture is 10 fps).
            pollUntil(OBSERVE_MS) { false }

            val s = stats
            val diag = "state=${player.playerState} events=${events.toList()} " +
                "decodedAudio=${s?.decodedAudio} decodedVideo=${s?.decodedVideo} " +
                "displayedPictures=${s?.displayedPictures} demuxReadBytes=${s?.demuxReadBytes} " +
                "playedAbuffers=${s?.playedAbuffers}"
            Log.i(TAG, diag)
            assertTrue("audio must decode; $diag", (s?.decodedAudio ?: 0) > 0)
            assertEquals("video must not decode; $diag", 0L, s!!.decodedVideo)
        } finally {
            player.stop()
            instr.runOnMainSync { player.vlcVout.detachViews() }
            surfaceTexture.release()
            media.release()
            player.release()
            libVLC.release()
            fixture.delete()
        }
    }

    private fun eventName(type: Int): String = when (type) {
        MediaPlayer.Event.Opening -> "Opening"
        MediaPlayer.Event.Buffering -> "Buffering"
        MediaPlayer.Event.Playing -> "Playing"
        MediaPlayer.Event.Paused -> "Paused"
        MediaPlayer.Event.Stopped -> "Stopped"
        MediaPlayer.Event.EndReached -> "EndReached"
        MediaPlayer.Event.EncounteredError -> "EncounteredError"
        MediaPlayer.Event.Vout -> "Vout"
        MediaPlayer.Event.ESAdded -> "ESAdded"
        MediaPlayer.Event.ESSelected -> "ESSelected"
        else -> "0x${type.toString(16)}"
    }

    private companion object {
        const val TAG = "VlcAudioOnlyTest"
        const val DECODE_DEADLINE_MS = 30_000L
        const val OBSERVE_MS = 2_000L
    }
}
