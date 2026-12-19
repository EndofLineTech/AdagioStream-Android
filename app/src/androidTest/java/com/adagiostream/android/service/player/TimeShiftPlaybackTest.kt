package com.adagiostream.android.service.player

import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * beads_adagio-6ir: the production [VLCPlayerWrapper] pausing and resuming a real-time live stream
 * through [TimeShiftBuffer] and libVLC, per stream format. The server is "live": what it sends
 * depends on the clock, not on the client, and like many providers it allows one connection.
 */
@RunWith(AndroidJUnit4::class)
class TimeShiftPlaybackTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val context get() = instr.targetContext
    private lateinit var server: ServerSocket
    private lateinit var wrapper: VLCPlayerWrapper
    private val scope = CoroutineScope(Dispatchers.Main)
    private val events = Collections.synchronizedList(mutableListOf<TimeShiftEvent>())
    private val startedAt = SystemClock.elapsedRealtime()
    private val streams = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val mostStreams = AtomicInteger()
    @Volatile private var online = true

    @Before
    fun setUp() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
        instr.runOnMainSync { wrapper = VLCPlayerWrapper(context, 1, CastManager(context)) }
        scope.launch { wrapper.timeShiftEvents.collect { events += it } }
    }

    @After
    fun tearDown() {
        instr.runOnMainSync { wrapper.stop(); wrapper.release() }
        scope.cancel()
        server.close()
    }

    private fun asset(name: String) = instr.context.assets.open(name).use { it.readBytes() }

    /** Broadcast position in seconds; the fixtures are 60 s long. */
    private fun airing() = (SystemClock.elapsedRealtime() - startedAt) / 1000.0 + 8

    private fun serve(s: Socket) {
        val path = s.getInputStream().bufferedReader().run { readLine().also { while (!readLine().isNullOrEmpty()) Unit } }.split(" ")[1]
        val out = s.getOutputStream()
        if (!online) return
        if (path == "/two-variants.m3u8") {
            val body = (0..1).joinToString("", "#EXTM3U\n") { "#EXT-X-STREAM-INF:BANDWIDTH=${it + 1}28000,CODECS=\"mp4a.40.2\"\n/hls/$it.m3u8\n" }
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
            out.flush()
            return
        }
        if (path.startsWith("/hls/")) {
            val ts = asset("timeshift.ts")
            fun packet(second: Int) = (ts.size.toLong() * second / 60 / 188 * 188).toInt()
            val body = if (path.endsWith(".m3u8")) {
                val last = airing().toInt() / 2
                ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:${last - 4}\n" +
                    (last - 4 until last).joinToString("") { "#EXTINF:2.0,\n$it.ts\n" }).toByteArray()
            } else {
                val n = path.substringAfterLast('/').removeSuffix(".ts").toInt()
                ts.copyOfRange(packet(n * 2), packet(n * 2 + 2))
            }
            val type = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
            out.flush()
            return
        }
        val bytes = asset(path.removePrefix("/"))
        out.write("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nConnection: close\r\n\r\n".toByteArray())
        streams.toList().filterNot(::isOpen).forEach { streams -= it } // don't wait for a write to fail
        streams += s
        mostStreams.accumulateAndGet(streams.size, ::maxOf)
        try {
            var sent = (bytes.size * (airing() - 2) / 60).toInt() // 2 s burst, cut anywhere
            while (online) {
                val to = minOf(bytes.size, (bytes.size * airing() / 60).toInt())
                out.write(bytes, sent, to - sent)
                out.flush()
                sent = to
                SystemClock.sleep(100)
            }
        } finally {
            streams -= s
        }
    }

    private fun isOpen(s: Socket) = try {
        s.soTimeout = 1
        s.getInputStream().read() != -1
    } catch (_: SocketTimeoutException) {
        true
    } catch (_: Exception) {
        false
    }

    private fun main(block: () -> Unit) = instr.runOnMainSync(block)
    private val state get() = wrapper.playbackState.value
    private val status get() = wrapper.timeShiftStatus.value

    private fun await(what: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "timed out: $what (state=$state status=$status events=$events)" }
            SystemClock.sleep(50)
        }
    }

    private fun play(path: String) {
        main { wrapper.play(Channel(id = path, name = path, streamURL = "http://127.0.0.1:${server.localPort}/$path", group = "test")) }
        await("playing") { state is PlaybackState.Playing && played() > 0 } // a pause before any sound is a plain one
        SystemClock.sleep(1_000)
    }

    private fun played() = wrapper.testMediaStats()?.playedAbuffers ?: 0

    /** Audio keeps coming out for [ms] without leaving "behind live". */
    private fun assertPlaysBehind(ms: Long) {
        await("behind") { state is PlaybackState.CatchingUp && wrapper.listeningSegmentStartMs.value > 0 && played() > 0 }
        val end = SystemClock.elapsedRealtime() + ms
        var last = played()
        while (SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(3_000) // at the fixtures' 16 kbps libVLC counts in large steps
            assertEquals(PlaybackState.CatchingUp, state)
            assertTrue("timer runs", wrapper.listeningSegmentStartMs.value > 0)
            val now = played()
            assertTrue("silence: $last -> $now", now > last)
            last = now
        }
    }

    private fun assertBehind(expectedMs: Long) {
        assertEquals(Mode.Behind, status?.mode)
        assertEquals(expectedMs.toDouble(), status!!.ms.toDouble(), 400.0)
    }

    private fun pauseResumeRoundTrip(path: String) {
        play(path)
        main { wrapper.pause() }
        assertEquals(PlaybackState.Paused, state)
        assertEquals(0L, wrapper.listeningSegmentStartMs.value)
        assertNull("no pill before 2 s", status)
        SystemClock.sleep(6_000)
        assertEquals(Mode.Paused, status?.mode)
        assertTrue("$status", status!!.ms in 4_000..6_500)
        main { wrapper.resume() }
        assertBehind(6_000)
        assertPlaysBehind(9_000) // past everything captured before the resume
        assertBehind(6_000)

        main { wrapper.pause() } // behind: the delay adds up, the player is only paused
        SystemClock.sleep(3_000)
        assertTrue("$status", status!!.ms in 8_000..9_500)
        main { wrapper.resume() }
        assertBehind(9_000)
        assertPlaysBehind(4_000)
        Log.i("TimeShiftPlaybackTest", "$path ok, events=$events mostStreams=$mostStreams")
    }

    @Test fun mp3() { pauseResumeRoundTrip("timeshift.mp3"); assertEquals("one connection at a time", 1, mostStreams.get()) }

    @Test fun aac() { pauseResumeRoundTrip("timeshift.aac"); assertEquals("one connection at a time", 1, mostStreams.get()) }

    @Test fun mpegTs() { pauseResumeRoundTrip("timeshift.ts"); assertEquals("one connection at a time", 1, mostStreams.get()) }

    @Test fun hls() = pauseResumeRoundTrip("hls/live.m3u8")

    @Test
    fun liveJumpsToLiveAndDeletesTheBuffer() {
        play("timeshift.mp3")
        main { wrapper.pause() }
        SystemClock.sleep(4_000)
        main { wrapper.resume() }
        assertPlaysBehind(2_000)
        assertEquals(1, File(context.cacheDir, "timeshift").list()!!.size)
        main { wrapper.seekToLive() }
        assertNull(status)
        await("live") { state is PlaybackState.Playing }
        assertEquals(TimeShiftEvent.JumpedToLive, events.last())
        await("no files left") { File(context.cacheDir, "timeshift").list()!!.isEmpty() }
    }

    @Test
    fun quickPauseCountsAsLiveAndWritesNothing() {
        play("timeshift.mp3")
        val before = played()
        main { wrapper.pause() }
        SystemClock.sleep(500)
        main { wrapper.resume() }
        await("playing on") { wrapper.listeningSegmentStartMs.value > 0 && played() > before }
        SystemClock.sleep(2_000)
        assertEquals(PlaybackState.Playing, state)
        assertNull(status)
        assertTrue(events.isEmpty())
        assertTrue("no files", File(context.cacheDir, "timeshift").list().orEmpty().isEmpty())
    }

    /** Samples can't be captured here; that the same player goes on without a lost buffer can be seen. */
    @Test
    fun aPauseKeepsThePlayerAndEverythingItHolds() {
        play("timeshift.aac")
        val before = played()
        main { wrapper.pause() }
        SystemClock.sleep(3_000) // libVLC pauses once its current read is done
        val paused = played()
        SystemClock.sleep(7_000)
        assertTrue("$before..$paused..${played()}", paused >= before && played() == paused)
        main { wrapper.resume() }
        await("goes on") { played() > paused } // a new player would count from 0
        SystemClock.sleep(3_000)
        assertEquals(0, wrapper.testMediaStats()!!.lostAbuffers)
        assertEquals("one connection throughout", 1, mostStreams.get())
    }

    private fun assertPlainPause(path: String) {
        play(path)
        main { wrapper.pause() }
        SystemClock.sleep(4_000)
        assertEquals(PlaybackState.Paused, state)
        assertNull(status)
        assertTrue("nothing kept", File(context.cacheDir, "timeshift").list().orEmpty().isEmpty())
        main { wrapper.resume() }
        await("live") { state is PlaybackState.Playing && played() > 0 }
        assertNull(status)
    }

    @Test fun severalVariantsPlayDirectly() = assertPlainPause("two-variants.m3u8")

    @Test
    fun theSettingTurnsItOff() {
        main { wrapper.saveAudioWhenPaused = false }
        assertPlainPause("timeshift.mp3")
    }

    @Test
    fun droppedStreamPlaysOutThenRejoinsLive() {
        play("timeshift.mp3")
        main { wrapper.pause() }
        SystemClock.sleep(5_000)
        online = false
        SystemClock.sleep(4_000) // drop, retry after 2 s, frozen
        val frozen = status!!.ms
        assertTrue("$frozen", frozen in 4_000..6_000)
        online = true
        main { wrapper.resume() }
        assertPlaysBehind(2_000)
        await("back to live") { events.lastOrNull() == TimeShiftEvent.BackToLive }
        assertEquals(PlaybackState.Playing, state)
        assertNull(status)
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instr.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    /** Takes the device's own network away and back; the test server is local, so it stays reachable. */
    @Test
    fun reconnectsByItselfAfterAnOutage() {
        play("timeshift.mp3")
        online = false
        await("error", 60_000) { state is PlaybackState.Error }
        online = true
        SystemClock.sleep(5_000)
        assertTrue("only the network brings it back: $state", state is PlaybackState.Error)
        try {
            shell("cmd connectivity airplane-mode enable")
            SystemClock.sleep(3_000)
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        await("playing again", 60_000) { state is PlaybackState.Playing && played() > 0 }
        assertEquals("one connection at a time", 1, mostStreams.get())
    }

    @Test
    fun pauseWithoutBufferCapturesNothingAndPlaysLive() {
        play("timeshift.mp3")
        main { wrapper.pause(buffer = false) }
        SystemClock.sleep(3_000)
        assertEquals(PlaybackState.Paused, state)
        assertNull(status)
        assertTrue("no capture traffic", streams.isEmpty())
        main { wrapper.resume() }
        await("live") { state is PlaybackState.Playing }
        assertNull(status)
    }

    @Test
    fun interruptionResumesFromTheBufferAndPermanentLossKeepsIt() {
        play("timeshift.mp3")
        val audio = context.getSystemService(AudioManager::class.java)
        fun request(gain: Int) = AudioFocusRequest.Builder(gain).setOnAudioFocusChangeListener { }.build()
        val call = request(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        audio.requestAudioFocus(call)
        await("interrupted") { status?.mode == Mode.Interrupted }
        SystemClock.sleep(2_000)
        audio.abandonAudioFocusRequest(call)
        assertPlaysBehind(2_000)
        val delay = status!!.ms

        val other = request(AudioManager.AUDIOFOCUS_GAIN)
        audio.requestAudioFocus(other)
        await("paused, buffer kept") { state is PlaybackState.Paused && status?.mode == Mode.Paused }
        SystemClock.sleep(2_000)
        audio.abandonAudioFocusRequest(other)
        SystemClock.sleep(500)
        assertEquals("no auto-resume", PlaybackState.Paused, state)
        main { wrapper.resume() }
        assertPlaysBehind(2_000)
        assertTrue(status!!.ms >= delay + 2_000)
    }
}
