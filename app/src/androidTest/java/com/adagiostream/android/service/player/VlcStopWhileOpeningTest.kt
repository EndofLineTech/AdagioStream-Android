package com.adagiostream.android.service.player

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * beads_adagio-ir7.17 regression: libVLC 3.x stop() joins the input thread, so stopping
 * a dead RTSP open blocks its caller for seconds. Drives real libVLC through the same
 * [VlcPlayerThread] stop/open path and event gate (Handler + Dispatchers.Main hops,
 * drop while [PlayerGenerations.isStale]) that [VLCPlayerWrapper] uses.
 *
 * Dead host: a local socket that accepts and never replies, so the RTSP open stalls.
 */
@RunWith(AndroidJUnit4::class)
class VlcStopWhileOpeningTest {

    @Test
    fun stopWhileOpeningDeadRtspDoesNotBlockCallerOrLeakStaleEvents() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val fixture = File(instr.targetContext.cacheDir, "video-av-fixture.mp4")
        instr.context.assets.open("video-av-fixture.mp4").use { i -> fixture.outputStream().use { i.copyTo(it) } }

        val server = ServerSocket(0)
        val requests = Collections.synchronizedList(mutableListOf<String>()) // first line of each RTSP request
        val held = Collections.synchronizedList(mutableListOf<Socket>())
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                held += s
                thread(isDaemon = true) { runCatching { s.getInputStream().bufferedReader().readLine()?.let(requests::add) } }
            }
        }
        val dead = "rtsp://127.0.0.1:${server.localPort}/x"

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val mainHandler = Handler(Looper.getMainLooper())
        val playerThread = VlcPlayerThread { mainHandler.post { scope.launch { it() } } } // as the wrapper
        val gens = playerThread.gens
        val libVLC = VlcFactory.libVLC(instr.targetContext, emptyList())
        val player = VlcFactory.mediaPlayer(libVLC)

        val raw = Collections.synchronizedList(mutableListOf<String>()) // everything libVLC emitted
        val handled = Collections.synchronizedList(mutableListOf<String>()) // what passed the stale gate
        var requested = false // Main only
        var requestedAt = 0L
        var newOpeningMs = -1L // request -> the new media's Opening handled
        player.setEventListener { e -> // libVLC delivers on the main looper; then the wrapper's launch hop
            scope.launch {
                val name = eventName(e.type) ?: return@launch
                if (requested) raw += name
                if (gens.isStale) return@launch
                if (requested) handled += name
                if (requested && name == "Opening") newOpeningMs = SystemClock.elapsedRealtime() - requestedAt
            }
        }

        var superseded: Media? = null
        try {
            instr.runOnMainSync { playerThread.open(player, playerThread.stop(player), Media(libVLC, Uri.parse(dead))) }
            waitUntil(10_000) { requests.any { "/x " in it } }
            assertTrue("dead RTSP open never connected: $requests", requests.any { "/x " in it })

            // While it is still opening: next (queued behind the blocking stop), then next again.
            var callerMs = 0L
            instr.runOnMainSync {
                val t0 = SystemClock.elapsedRealtime()
                requested = true
                requestedAt = t0
                val skipped = Media(libVLC, Uri.parse("rtsp://127.0.0.1:${server.localPort}/superseded")).also { superseded = it }
                playerThread.open(player, playerThread.stop(player), skipped)
                playerThread.open(player, playerThread.stop(player), Media(libVLC, fixture.absolutePath))
                callerMs = SystemClock.elapsedRealtime() - t0
            }

            waitUntil(30_000) { "Playing" in handled || "EncounteredError" in handled }
            instr.waitForIdleSync()
            val diag = "callerMs=$callerMs newOpeningMs=$newOpeningMs raw=${raw.toList()} handled=${handled.toList()} requests=${requests.toList()}"
            Log.i(TAG, diag)

            assertTrue("caller blocked ${callerMs}ms; $diag", callerMs < 100)
            assertTrue("the dead-RTSP stop didn't stall vlc-player, so nothing is reproduced; $diag", newOpeningMs >= 1_000)
            assertTrue("the dead media's Stopped must reach the gate (else the test proves nothing); $diag", "Stopped" in raw)
            assertFalse("stale Stopped reached the handler; $diag", "Stopped" in handled)
            assertEquals("only the new media's Opening may reach the handler; $diag", 1, handled.count { it == "Opening" })
            assertEquals("first handled event must be the new media's Opening; $diag", "Opening", handled.firstOrNull())
            assertTrue("new media must reach Playing; $diag", "Playing" in handled)
            assertFalse("new media errored; $diag", "EncounteredError" in handled)
            assertTrue("superseded open must release its Media; $diag", superseded!!.isReleased)
            assertFalse("superseded open must never run; $diag", requests.any { "/superseded" in it })
        } finally {
            instr.runOnMainSync { requested = false }
            instr.runOnMainSync { playerThread.stop(player) { player.release(); libVLC.release() } }
            playerThread.shutdown()
            scope.cancel()
            held.forEach { runCatching { it.close() } }
            server.close()
            fixture.delete()
        }
    }

    private fun waitUntil(timeoutMs: Long, done: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && !done()) SystemClock.sleep(50)
    }

    private fun eventName(type: Int): String? = when (type) {
        MediaPlayer.Event.Opening -> "Opening"
        MediaPlayer.Event.Buffering -> null // noisy; not part of the claim
        MediaPlayer.Event.Playing -> "Playing"
        MediaPlayer.Event.Paused -> "Paused"
        MediaPlayer.Event.Stopped -> "Stopped"
        MediaPlayer.Event.EndReached -> "EndReached"
        MediaPlayer.Event.EncounteredError -> "EncounteredError"
        else -> null
    }

    private companion object {
        const val TAG = "VlcStopWhileOpeningTest"
    }
}
