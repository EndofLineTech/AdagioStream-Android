package com.adagiostream.android.service.player

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** A live server: each accepted connection gets [head], then whatever the test [send]s. */
internal class LiveServer(private val head: String = "HTTP/1.0 200 OK\r\nContent-Type: audio/mpeg\r\n\r\n") : AutoCloseable {
    val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val sockets: MutableList<Socket> = Collections.synchronizedList(mutableListOf())
    val url = "http://127.0.0.1:${server.localPort}/live"
    init {
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                val reader = s.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) Unit
                s.getOutputStream().write(head.toByteArray())
                synchronized(sockets) { if (closed) s.close() else sockets += s } // late: close() has passed
            }
        }
    }
    fun send(bytes: ByteArray) = sockets.last().getOutputStream().run { write(bytes); flush() }
    private var closed = false // under the lock of [sockets]

    // Kotlin's forEach iterates without the list's lock while the accept thread may still add (beads_adagio-1izb).
    override fun close() {
        server.close()
        synchronized(sockets) { closed = true; sockets.toList() }.forEach { it.close() }
    }
}

/** beads_adagio-6ir: the capture, over real sockets and files. Time is faked through the clock. */
class TimeShiftBufferTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = AtomicLong(1_000_000)
    private lateinit var dir: File
    private val closeables = mutableListOf<AutoCloseable>()
    private val events: MutableList<TimeShiftBuffer.Event> = Collections.synchronizedList(mutableListOf())

    @Before fun setUp() { dir = File(tmp.root, "timeshift/one") }

    @After fun tearDown() { closeables.forEach { runCatching { it.close() } } }

    private fun buffer(
        url: String, maxBytes: Long = Long.MAX_VALUE, maxMemoryBytes: Long = 4L shl 20, maxUnreadBytes: Long = 32L shl 20,
        retryDelayMs: Long = 50, freeBytes: () -> Long = { Long.MAX_VALUE },
    ) = TimeShiftBuffer(
        dir, OkHttpClient(), url, now::get, bufferMs = 1_000, userAgent = "VLC/3 LibVLC/3",
        retryDelayMs, maxBytes, maxMemoryBytes, maxUnreadBytes, freeBytes, events::add,
    ).also { closeables += it }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    private fun live(head: String? = null) = (if (head == null) LiveServer() else LiveServer(head)).also { closeables += it }

    private fun LiveServer.connected(n: Int = 1) = eventually("connection $n") { sockets.size == n }

    /** Sends one second of "audio" per fake second, waiting for each to be captured. */
    private fun LiveServer.stream(buf: TimeShiftBuffer, seconds: Int, chunk: ByteArray = mp3Frames(10)) = repeat(seconds) {
        val before = buf.end
        send(chunk)
        eventually("second $it") { buf.end == before + chunk.size }
        now.addAndGet(1_000)
    }

    /** A paused listener: everything is kept. */
    private fun TimeShiftBuffer.pause() { behind = true; keep() }

    private fun drain(buf: TimeShiftBuffer, fromMs: Long = 0) =
        ByteArrayOutputStream().also { buf.copyTo(it, fromMs) { Long.MAX_VALUE } }.toByteArray()

    /** Of a capture that goes on. */
    private fun drainNow(buf: TimeShiftBuffer): ByteArray {
        val out = ByteArrayOutputStream()
        thread(isDaemon = true) { buf.copyTo(out) { Long.MAX_VALUE } }
        eventually("read") { out.size().toLong() == buf.end }
        return out.toByteArray()
    }

    private fun serve(respond: (RecordedRequest) -> MockResponse.Builder) = MockWebServer().also { closeables += it }.apply {
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = respond(request).build() }
        start()
    }
    private fun body(bytes: ByteArray) = MockResponse.Builder().body(Buffer().write(bytes))
    /** Like a radio server: no length, ends when the connection does. */
    private fun endless(bytes: ByteArray) = body(bytes).removeHeader("Content-Length").onResponseEnd(SocketEffect.ShutdownConnection)

    // ---- what is kept, and where --------------------------------------------

    @Test
    fun `live radio is held in memory only, and the same reader goes on when a pause moves it to files`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        val out = ByteArrayOutputStream()
        val reader = thread { buf.copyTo(out) { Long.MAX_VALUE } }
        live.stream(buf, 60)
        eventually("follow") { out.size() == 60 * 4170 }
        assertFalse("nothing on storage while live", dir.exists())
        assertEquals(listOf(TimeShiftBuffer.Event.Playable), events)

        buf.pause()
        live.stream(buf, 30)
        assertTrue(dir.list()!!.isNotEmpty())
        eventually("follow files") { out.size() == 90 * 4170 }
        // A player that died in the pause is reopened a player's buffer before it: that was still in memory.
        val cushion = ByteArrayOutputStream()
        val second = thread { buf.copyTo(cushion, fromMs = 1_000_000 + 59_000) { Long.MAX_VALUE } }
        eventually("cushion") { cushion.size() == 31 * 4170 }
        buf.close()
        reader.join(5_000); second.join(5_000)
        assertFalse(reader.isAlive)
        assertArrayEquals(mp3Frames(900), out.toByteArray())
    }

    @Test
    fun `playback starts on a whole frame, wherever the station cut in`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        val cut = mp3Frames(20).let { it.copyOfRange(100, it.size) }
        live.send(cut)
        eventually("captured") { buf.end == cut.size.toLong() }
        live.close()
        eventually("end") { buf.snapshot().ended }
        // Through a pipe libVLC isn't told the type, and recognises MP3 and AAC only by how they begin.
        assertArrayEquals(mp3Frames(19), ByteArrayOutputStream().also { buf.copyTo(it) { Long.MAX_VALUE } }.toByteArray())
    }

    @Test
    fun `a player reopened while live starts with the oldest audio still there`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        val heard = ByteArrayOutputStream()
        val reader = thread(isDaemon = true) { buf.copyTo(heard) { Long.MAX_VALUE } }
        fun arrive(frames: ByteArray) {
            val before = buf.end
            live.send(frames)
            // Read, and the buffer knows: the reader is back at the edge, waiting for more.
            eventually("read") { buf.end == before + frames.size && heard.size().toLong() == buf.end && reader.state == Thread.State.TIMED_WAITING }
        }
        arrive(mp3Frames(10))
        now.addAndGet(50) // too soon for a mark of its own
        arrive(mp3Frames(10))
        now.addAndGet(975) // the first is now older than the 1 s cushion, the second isn't
        arrive(mp3Frames(10))
        val out = ByteArrayOutputStream()
        thread(isDaemon = true) { buf.copyTo(out, fromMs = now.get() - buf.cushionMs) { Long.MAX_VALUE } }
        eventually("both that are left") { out.size() == 2 * 4_170 }
    }

    @Test
    fun `audio the player hasn't read is never dropped - it goes to files past the memory limit`() {
        val live = live()
        val buf = buffer(live.url, maxMemoryBytes = 20_000).apply { start() }
        live.connected()
        live.stream(buf, 30)
        assertTrue(dir.list()!!.isNotEmpty())
        live.close()
        eventually("end") { buf.snapshot().ended }
        assertArrayEquals(mp3Frames(300), drain(buf))
    }

    @Test
    fun `rolls - keeps 120 s and the player's cushion, deletes older files and restarts on a whole frame`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        // 3 bytes of a cut frame first, so every offset in the buffer is off the frame grid.
        live.send(byteArrayOf(1, 2, 3) + mp3Frames(3))
        eventually("head") { buf.end == 1_254L }
        buf.pause()
        val start = now.get()
        live.stream(buf, 300)
        val onDisk = dir.listFiles()!!.sumOf { it.length() }
        assertTrue("on disk: $onDisk", onDisk in 121L * 4170..151L * 4170)

        live.close()
        eventually("end") { buf.snapshot().ended }
        val tail = drain(buf, fromMs = start + 179_000)
        assertEquals(0, frameStart(tail, tail.size))
        assertEquals(121.0 * 4170, tail.size.toDouble(), 4170.0)
    }

    @Test
    fun `the byte limit shortens the window, and a resume from its far end still plays on`() {
        val live = live()
        val second = mp3Frames(100) // large next to a read, as at video bitrates
        val maxBytes = 60L * second.size
        val buf = buffer(live.url, maxBytes).apply { start() }
        live.connected()
        buf.pause()
        val start = now.get()
        fun held() = TimeShiftPolicy.holdAction(now.get() - start, start, false, buf.snapshot())
        var most = 0L
        val shown = mutableSetOf<TimeShiftPolicy.HoldAction>()
        repeat(150) {
            live.stream(buf, 1, second)
            most = maxOf(most, dir.listFiles()!!.sumOf { it.length() })
            if (it >= 100) shown += held()
        }
        assertTrue("on disk: $most", most in maxBytes / 2..maxBytes)
        val snap = buf.snapshot()
        assertFalse(snap.ended)
        assertTrue("window: ${snap.windowMs}", snap.windowMs in 40_000L..60_000L)
        assertEquals("the status holds still", setOf(TimeShiftPolicy.HoldAction.Show(TimeShiftStatus(TimeShiftStatus.Mode.Paused, snap.windowMs))), shown)
        val from = (TimeShiftPolicy.resumePlan(false, now.get() - start, start, snap) as TimeShiftPolicy.ResumePlan.Reopen).heardAtMs
        assertEquals(now.get() - snap.windowMs, from)

        // A player reading in real time from there isn't overtaken by the deletions, even if the bitrate rises 10%.
        val out = ByteArrayOutputStream()
        val pace = Semaphore(0)
        val sink = object : OutputStream() {
            override fun write(b: Int) = error("unused")
            override fun write(b: ByteArray, off: Int, len: Int) { for (i in off until off + len) { pace.acquire(); out.write(b[i].toInt()) } }
        }
        val reader = thread { buf.copyTo(sink, from - buf.cushionMs) { Long.MAX_VALUE } }
        repeat(45) {
            live.stream(buf, 1, mp3Frames(110))
            pace.release(second.size)
            eventually("read second $it") { out.size() == (it + 1) * second.size }
        }
        assertTrue("reader cut off", reader.isAlive)
        pace.release(Int.MAX_VALUE / 2)
    }

    @Test
    fun `storage filling up freezes the buffer with what it has`() {
        val live = live()
        val free = AtomicLong(Long.MAX_VALUE)
        val buf = buffer(live.url, freeBytes = free::get).apply { start() }
        live.connected()
        buf.pause()
        live.stream(buf, 10)
        free.set(1_000)
        live.send(mp3Frames(10)) // due a new file
        eventually("freeze") { buf.snapshot().ended }
        assertTrue(buf.snapshot().edgeMs > 0)
        assertArrayEquals(mp3Frames(100), drain(buf))
        Thread.sleep(100)
        assertEquals("no retry", 1, live.sockets.size)
    }

    @Test
    fun `full storage doesn't disturb live radio, and a pause then keeps nothing`() {
        val live = live()
        val buf = buffer(live.url, freeBytes = { 0 }).apply { start() }
        live.connected()
        live.stream(buf, 5)
        assertFalse(buf.snapshot().ended)
        val pausedAt = now.get()
        buf.pause()
        live.send(mp3Frames(10))
        eventually("end") { buf.snapshot().ended }
        now.addAndGet(5_000)
        assertEquals(TimeShiftPolicy.HoldAction.Discard, TimeShiftPolicy.holdAction(5_000, pausedAt, false, buf.snapshot()))
    }

    // ---- drops --------------------------------------------------------------

    @Test
    fun `live, a drop is retried at once, and each retry that brings audio earns another`() {
        val live = live()
        val buf = buffer(live.url, retryDelayMs = 4_000).apply { start() }
        live.connected()
        val startedNs = System.nanoTime()
        repeat(3) {
            live.stream(buf, 5)
            live.sockets.last().close()
            live.connected(it + 2)
        }
        assertTrue("no waiting", System.nanoTime() - startedNs < 4_000_000_000)
        live.stream(buf, 2)
        assertFalse(buf.snapshot().ended)
        live.close()
        eventually("end") { buf.snapshot().ended }
        assertArrayEquals(mp3Frames(170), drain(buf))
        assertEquals("a capture that has played ends quietly", listOf(TimeShiftBuffer.Event.Playable), events)
    }

    @Test
    fun `another network drops the connection, opens one at once, and uses up no retry`() {
        val live = live()
        val buf = buffer(live.url, retryDelayMs = 4_000).apply { start() }
        live.connected()
        live.stream(buf, 1)
        val startedNs = System.nanoTime()
        repeat(3) { // no audio in between
            val old = live.sockets.last()
            assertTrue(buf.reconnect())
            live.connected(it + 2)
            assertEquals("never two", -1, old.getInputStream().read())
        }
        assertTrue("no waiting", System.nanoTime() - startedNs < 4_000_000_000)
        live.stream(buf, 1)
        assertArrayEquals(mp3Frames(20), drainNow(buf))
        live.close()
        eventually("end") { buf.snapshot().ended }
        assertFalse("nothing left to reconnect", buf.reconnect())
    }

    @Test
    fun `another network before the first answer starts over, as the same start`() {
        val live = LiveServer("").also { closeables += it } // accepts, and says nothing
        val buf = buffer(live.url).apply { start() }
        live.connected()
        buf.reconnect()
        live.connected(2)
        assertTrue(events.isEmpty())
        live.send(("HTTP/1.0 200 OK\r\nContent-Type: audio/mpeg\r\n\r\n").toByteArray() + mp3Frames(10))
        eventually("playable") { events.toList() == listOf(TimeShiftBuffer.Event.Playable) }
    }

    @Test
    fun `hls - another network doesn't wait for the next poll`() {
        val first = AtomicLong(10)
        val server = rolling(first, targetSeconds = 120) // a poll a minute, far beyond what we wait for
        val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
        eventually("segments") { buf.end == 3 * 3_760L }
        repeat(3) {
            val polls = server.requestCount
            buf.reconnect()
            eventually("poll") { server.requestCount > polls }
        }
        first.set(11)
        buf.reconnect()
        eventually("nothing twice, nothing missing") { buf.end == 4 * 3_760L }
    }

    @Test
    fun `a retry that fails freezes the buffer`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        buf.pause()
        live.stream(buf, 3)
        val edge = now.get() - 1_000
        live.sockets.last().close()
        live.connected(2)
        live.sockets.last().close()
        eventually("freeze") { buf.snapshot().ended }
        now.addAndGet(60_000)
        assertEquals("the edge stays at the last captured byte", edge, buf.snapshot().edgeMs)
        assertEquals(2, live.sockets.size)
        assertArrayEquals(mp3Frames(30), drain(buf))
    }

    @Test
    fun `audio after the app was frozen during a pause isn't kept - what was saved plays, then live (E9, parity-t68_53)`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        live.stream(buf, 2)
        val pausedAt = now.get()
        buf.pause()
        live.stream(buf, 5)
        val edge = now.get() - 1_000
        now.addAndGet(60_000) // the system froze the app for a minute
        assertEquals("the edge is the last byte, not now", edge, buf.snapshot().edgeMs)
        live.send(mp3Frames(10)) // the connection wakes up with audio from after the gap
        eventually("over") { buf.snapshot().ended }
        assertEquals(edge, buf.snapshot().edgeMs)
        assertArrayEquals("what was saved, nothing from after the gap", mp3Frames(70), drain(buf))
        Thread.sleep(100)
        assertEquals("no retry", 1, live.sockets.size)
        assertEquals(
            TimeShiftPolicy.HoldAction.Show(TimeShiftStatus(TimeShiftStatus.Mode.Paused, edge - pausedAt)),
            TimeShiftPolicy.holdAction(now.get() - pausedAt, pausedAt, false, buf.snapshot()),
        )
        assertEquals(TimeShiftPolicy.ResumePlan.Reopen(pausedAt), TimeShiftPolicy.resumePlan(false, now.get() - pausedAt, pausedAt, buf.snapshot()))
    }

    @Test
    fun `live, a short silence keeps the edge at now`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        live.stream(buf, 2)
        now.addAndGet(9_000)
        assertEquals(now.get(), buf.snapshot().edgeMs)
        live.stream(buf, 1)
        assertFalse(buf.snapshot().ended)
    }

    @Test
    fun `a reconnected transport stream ends the pipe at the break, and the next one starts there`() {
        for (readerWaits in listOf(true, false)) {
            val live = live()
            val buf = buffer(live.url).apply { start() }
            live.connected()
            val before = tsPackets(20)
            val after = tsPackets(30).also { it[5] = 99 }
            val out = ByteArrayOutputStream()
            var next: Long? = null
            fun read() = thread { next = buf.copyTo(out) { Long.MAX_VALUE } }
            live.stream(buf, 1, before)
            val early = if (readerWaits) read() else null // at the edge when the break arrives
            if (readerWaits) { eventually("caught up") { out.size() == before.size }; Thread.sleep(50) }
            live.sockets.last().close()
            live.connected(2)
            live.stream(buf, 1, after)
            val reader = early ?: read()
            reader.join(5_000)
            assertFalse("waiting=$readerWaits: the pipe went on past the break", reader.isAlive)
            assertArrayEquals(before, out.toByteArray())
            assertEquals(before.size.toLong(), next)
            out.reset()
            thread { buf.copyTo(out, fromOffset = next!!) { Long.MAX_VALUE } }
            eventually("second pipe") { out.size() == after.size }
            assertArrayEquals(after, out.toByteArray())
            buf.close()
        }
    }

    @Test
    fun `a reader starved longer than its idle limit ends instead of playing silence`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        live.stream(buf, 2)
        val out = ByteArrayOutputStream()
        val reader = thread { buf.copyTo(out) { 5_000 } }
        eventually("drain") { out.size() == 2 * 4170 }
        Thread.sleep(50)
        assertTrue(reader.isAlive)
        now.addAndGet(10_000)
        reader.join(5_000)
        assertFalse(reader.isAlive)
    }

    // ---- what is left to libVLC ----------------------------------------------

    private fun firstEvent(url: String): TimeShiftBuffer.Event {
        events.clear()
        val buf = buffer(url).apply { start() }
        eventually("event for $url") { events.isNotEmpty() }
        if (events[0] != TimeShiftBuffer.Event.Playable) assertTrue(buf.snapshot().ended)
        return events[0].also { buf.close() }
    }

    @Test
    fun `an unsupported format goes direct at once, and only after our connection is closed`() {
        val live = live()
        val atEvent = CountDownLatch(1)
        val buf = TimeShiftBuffer(dir, OkHttpClient(), live.url, now::get, 1_000, "x", onEvent = {
            if (it is TimeShiftBuffer.Event.Direct && live.sockets.last().getInputStream().read() == -1) atEvent.countDown()
        }).also { closeables += it }
        buf.start()
        live.connected()
        live.send("OggS".toByteArray() + ByteArray(5_000) { (it % 100).toByte() }) // and the server keeps the connection open
        eventually("direct") { atEvent.count == 0L }
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `whatever can't be captured live goes direct, errors fail as they did`() {
        val media = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n/s.ts\n"
        val server = serve { request ->
            when (request.url.encodedPath) {
                "/file.mp3" -> body(mp3Frames(100))
                "/variants.m3u8" -> body("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nb.m3u8\n".toByteArray())
                "/vod.m3u8" -> body((media + "#EXT-X-ENDLIST\n").toByteArray())
                "/enc.m3u8" -> body(media.replace("#EXTINF", "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF").toByteArray())
                "/list.m3u" -> body("#EXTM3U\n#EXTINF:-1,x\nhttp://h/s.mp3\n".toByteArray())
                "/huge.m3u8" -> body("#EXTM3U\n".toByteArray() + ByteArray(2 shl 20) { '\n'.code.toByte() })
                "/ftp" -> MockResponse.Builder().code(302).setHeader("Location", "ftp://h/x")
                "/digest" -> MockResponse.Builder().code(401).setHeader("WWW-Authenticate", "Digest realm=\"r\", nonce=\"n\"")
                "/noise" -> endless(ByteArray(70_000) { (it % 100).toByte() })
                "/live.mp3" -> endless(mp3Frames(100))
                "/empty" -> endless(ByteArray(0))
                "/full" -> endless(ByteArray(0)).setHeader("icy-name", "x")
                "/loop" -> MockResponse.Builder().code(302).setHeader("Location", "/loop")
                else -> MockResponse.Builder().code(403)
            }
        }
        for (path in listOf("file.mp3", "variants.m3u8", "vod.m3u8", "enc.m3u8", "list.m3u", "huge.m3u8", "ftp", "digest", "noise", "loop")) {
            assertTrue(path, firstEvent(server.url("/$path").toString()) is TimeShiftBuffer.Event.Direct)
        }
        assertTrue(firstEvent("rtsp://127.0.0.1/x") is TimeShiftBuffer.Event.Direct)
        assertEquals(TimeShiftBuffer.Event.Playable, firstEvent(server.url("/live.mp3").toString()))
        assertEquals(TimeShiftBuffer.Event.Failed(icecastFull = false), firstEvent(server.url("/403").toString()))
        assertEquals(TimeShiftBuffer.Event.Failed(icecastFull = false), firstEvent(server.url("/empty").toString()))
        assertEquals(TimeShiftBuffer.Event.Failed(icecastFull = true), firstEvent(server.url("/full").toString()))
        server.close()
        assertEquals(TimeShiftBuffer.Event.Failed(icecastFull = false), firstEvent(server.url("/live.mp3").toString()))
    }

    @Test
    fun `a server that stalls before its format is clear goes direct after 5 s`() {
        val live = live()
        buffer(live.url).start()
        live.connected()
        live.send(mp3Frames(1)) // one frame proves nothing
        eventually("direct") { events.singleOrNull() is TimeShiftBuffer.Event.Direct }
    }

    @Test
    fun `a stream that outruns a live player isn't live`() {
        val live = live()
        val buf = buffer(live.url, maxUnreadBytes = 100_000).apply { start() }
        live.connected()
        runCatching { live.send(mp3Frames(400)) }
        eventually("direct") { events.lastOrNull() is TimeShiftBuffer.Event.Direct }
        assertEquals(TimeShiftBuffer.Event.Playable, events.first())
        assertTrue(buf.snapshot().ended)
    }

    // ---- requests ------------------------------------------------------------

    @Test
    fun `asks as libVLC does, and keeps a cookie set on the way`() {
        val server = serve { request ->
            if (request.url.encodedPath == "/go") MockResponse.Builder().code(302).setHeader("Location", "/live").setHeader("Set-Cookie", "sid=abc; Path=/")
            else endless(mp3Frames(100))
        }
        assertEquals(TimeShiftBuffer.Event.Playable, firstEvent(server.url("/go").toString()))
        server.takeRequest()
        val headers = server.takeRequest().headers
        assertEquals("VLC/3 LibVLC/3", headers["User-Agent"])
        assertEquals("*/*", headers["Accept"])
        assertEquals("en_US", headers["Accept-Language"])
        assertEquals("bytes=0-", headers["Range"])
        assertEquals("1", headers["Icy-MetaData"]) // as iOS: the station's titles come with its audio (parity-6kw)
        assertNull(headers["Accept-Encoding"])
        assertEquals("sid=abc", headers["Cookie"])
    }

    /** beads_adagio-ang7 (parity-6kw): as iOS ICYFilter, the player gets the audio alone and the app the titles. */
    @Test
    fun `an Icecast station's titles are taken out of its audio and reported`() {
        val audio = mp3Frames(10)
        fun meta(text: String) = text.toByteArray().let { byteArrayOf(((it.size + 15) / 16).toByte()) + it.copyOf((it.size + 15) / 16 * 16) }
        val blocks = listOf(meta("StreamTitle='A - One';StreamUrl='http://x';"), byteArrayOf(0), meta("StreamTitle='B - Two';"), byteArrayOf(0))
        val body = audio.toList().chunked(1_000).flatMapIndexed { i, chunk -> chunk + (blocks.getOrNull(i)?.toList() ?: emptyList()) }.toByteArray()
        var first = true
        val server = serve {
            if (first.also { first = false }) endless(body).setHeader("icy-metaint", "1000") else MockResponse.Builder().code(404)
        }
        val buf = buffer(server.url("/live").toString()).apply { start() }
        eventually("ended") { buf.snapshot().ended }
        assertArrayEquals(audio, drain(buf))
        assertEquals(listOf("A - One", "B - Two"), events.filterIsInstance<TimeShiftBuffer.Event.Title>().map { it.text })
    }

    /** As iOS LiveCaptureTests: a SHOUTcast v1 server answers ICY 200 OK, which OkHttp takes as HTTP/1.0. */
    @Test
    fun `an ICY 200 OK station is captured, with its titles`() {
        val live = live("ICY 200 OK\r\nicy-name: Test\r\nicy-metaint: 1000\r\nContent-Type: audio/mpeg\r\n\r\n")
        val buf = buffer(live.url).apply { start() }
        live.connected()
        val audio = mp3Frames(10)
        val title = "StreamTitle='A - One';".toByteArray().let { byteArrayOf(2) + it.copyOf(32) }
        // A length byte after every 1000 bytes of audio: the title, then empty blocks.
        live.send(audio.toList().chunked(1_000).flatMapIndexed { i, chunk -> chunk + if (chunk.size < 1_000) emptyList() else if (i == 0) title.toList() else listOf(0.toByte()) }.toByteArray())
        eventually("captured") { buf.end == audio.size.toLong() }
        eventually("title") { TimeShiftBuffer.Event.Title("A - One") in events }
        assertEquals(TimeShiftBuffer.Event.Playable, events.first { it !is TimeShiftBuffer.Event.Title })
        assertArrayEquals(audio, drainNow(buf))
    }

    @Test
    fun `characters libVLC accepts unencoded are captured too`() {
        val server = serve { endless(mp3Frames(10)) }
        val buf = buffer(server.url("/").toString() + "live/me too/p|w^1%/7.mp3").apply { start() }
        eventually("data") { buf.end == 4170L }
        assertEquals("/live/me%20too/p%7Cw%5E1%/7.mp3", server.takeRequest().url.encodedPath)
    }

    @Test
    fun `credentials in the URL are sent as basic auth`() {
        val server = serve { MockResponse.Builder().code(404) }
        buffer("http://me:pw@${server.hostName}:${server.port}/s").start()
        assertEquals("Basic bWU6cHc=", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun `close drops the connection, ends the reader and deletes the files`() {
        val live = live()
        val buf = buffer(live.url).apply { start() }
        live.connected()
        buf.pause()
        live.stream(buf, 2)
        val reader = thread { buf.copyTo(ByteArrayOutputStream()) { Long.MAX_VALUE } }
        assertTrue(dir.exists())
        buf.close()
        buf.awaitDisconnected()
        assertEquals("server sees the disconnect", -1, live.sockets.last().getInputStream().read())
        reader.join(5_000)
        assertFalse(reader.isAlive)
        eventually("delete") { !dir.exists() }
    }

    @Test
    fun `closed before it started never connects`() {
        val live = live()
        buffer(live.url).apply { close(); start() }
        Thread.sleep(100)
        assertEquals(0, live.sockets.size)
        assertFalse(dir.exists())
    }

    // ---- HLS -----------------------------------------------------------------

    @Test
    fun `hls - follows the live playlist and stores segments back to back`() {
        val segment = { i: Int -> tsPackets(20).also { it[5] = i.toByte() } }
        val first = AtomicLong(10)
        val server = serve { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("master.m3u8") -> body("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nsub/media.m3u8\n".toByteArray())
                path.endsWith("sub/media.m3u8") -> {
                    val f = first.get()
                    val ended = if (f == 12L) "#EXT-X-ENDLIST\n" else ""
                    if (f < 12) first.incrementAndGet()
                    body(("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$f\n" +
                        (f until f + 5).joinToString("") { "#EXTINF:1,\n$it.ts\n" } + ended).toByteArray())
                }
                else -> body(segment(path.substringAfterLast('/').removeSuffix(".ts").toInt()))
            }
        }
        val buf = buffer(server.url("/live/master.m3u8").toString()).apply { start() }
        eventually("end") { buf.snapshot().ended }
        // Starts three segments back (12), then 15 and 16 as the playlist moves on.
        assertArrayEquals((12..16).map(segment).reduce(ByteArray::plus), drain(buf))
        assertEquals("the three segments, as that is longer than the player's buffer", 3_000L, buf.cushionMs)
    }

    /** [respond] gets the number of each segment asked for; the playlist ends on its second load. */
    private fun hls(tagBefore3: String = "", respond: (Int) -> MockResponse.Builder): TimeShiftBuffer {
        val loads = AtomicLong()
        val server = serve { request ->
            val path = request.url.encodedPath
            if (!path.endsWith(".m3u8")) respond(path.substringAfterLast('/').removeSuffix(".ts").toInt())
            else body(("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n" +
                (1..3).joinToString("") { (if (it == 3) tagBefore3 else "") + "#EXTINF:1,\n$it.ts\n" } +
                (if (loads.incrementAndGet() > 1) "#EXT-X-ENDLIST\n" else "")).toByteArray())
        }
        val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
        eventually("end") { buf.snapshot().ended }
        return buf
    }

    @Test
    fun `hls - a segment cut off by a drop is completed, not stored twice`() {
        val segment = { i: Int -> tsPackets(40).also { b -> for (p in 0 until 40) { b[p * 188 + 5] = i.toByte(); b[p * 188 + 6] = p.toByte() } } }
        val drops = AtomicLong(1)
        val buf = hls { n ->
            val bytes = segment(n)
            if (n != 2 || drops.getAndDecrement() <= 0) body(bytes)
            else MockResponse.Builder().body(Buffer().write(bytes, 0, 3_000)).setHeader("Content-Length", bytes.size).onResponseEnd(SocketEffect.ShutdownConnection)
        }
        assertArrayEquals((1..3).map(segment).reduce(ByteArray::plus), drain(buf))
    }

    @Test
    fun `hls - a discontinuity ends the pipe there`() {
        val buf = hls("#EXT-X-DISCONTINUITY\n") { body(tsPackets(20)) }
        val out = ByteArrayOutputStream()
        assertEquals(2 * 3_760L, buf.copyTo(out) { Long.MAX_VALUE })
        assertEquals(2 * 3_760, out.size())
        assertNull(buf.copyTo(out, fromOffset = 2 * 3_760L) { Long.MAX_VALUE })
        assertEquals(3 * 3_760, out.size())
    }

    /** A live playlist of three 2 s segments from [first], or of none if that is [EMPTY]. Each [segment] carries its number. */
    private fun rolling(first: AtomicLong, segment: (Int) -> ByteArray = ::segment, targetSeconds: Int = 2) = serve { request ->
        val path = request.url.encodedPath
        if (!path.endsWith(".m3u8")) body(segment(path.substringAfterLast('/').removeSuffix(".ts").toInt()))
        else first.get().let { f ->
            body(("#EXTM3U\n#EXT-X-TARGETDURATION:$targetSeconds\n" + if (f == EMPTY) "#EXT-X-MEDIA-SEQUENCE:0\n" else
                "#EXT-X-MEDIA-SEQUENCE:$f\n" + (f..f + 2).joinToString("") { "#EXTINF:2,\n$it.ts\n" }).toByteArray())
        }
    }
    private val EMPTY = -1L

    /** Waits until the capture has dealt with [n] playlists asked for from now on: the next request comes only after that. */
    private fun MockWebServer.polled(n: Int) {
        val asked = requestCount
        eventually("$n polls") { requestCount > asked + n }
    }
    private fun segment(n: Int) = tsPackets(20).also { it[5] = n.toByte() }

    @Test
    fun `hls - a playlist that is briefly out of date replays nothing`() {
        val first = AtomicLong(10)
        val server = rolling(first)
        val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
        eventually("segments") { buf.end == 3 * 3_760L }
        first.set(9) // another server, a segment behind
        server.polled(2)
        assertEquals(3 * 3_760L, buf.end)
        first.set(11)
        eventually("next segment") { buf.end == 4 * 3_760L }
        first.set(12)
        eventually("the one after") { buf.end == 5 * 3_760L }
        val out = ByteArrayOutputStream()
        thread { buf.copyTo(out) { Long.MAX_VALUE } }
        eventually("read") { out.size() == 5 * 3_760 }
        assertArrayEquals((10..14).map(::segment).reduce(ByteArray::plus), out.toByteArray())
    }

    @Test
    fun `hls - an empty playlist is no restart`() {
        val first = AtomicLong(EMPTY)
        val server = rolling(first)
        val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
        eventually("polls") { server.requestCount >= 2 }
        first.set(10)
        eventually("segments") { buf.end == 3 * 3_760L }
        assertEquals("the first segments count, not the empty playlist", 6_000L, buf.cushionMs)
        first.set(EMPTY)
        server.polled(1)
        first.set(11)
        eventually("next segment") { buf.end >= 4 * 3_760L }
        assertArrayEquals("nothing twice", (10..13).map(::segment).reduce(ByteArray::plus), drainNow(buf))
    }

    /** [n]'s segment, starting at [seconds] on the stream's clock: a PCR in its third packet, as after the tables. */
    private fun clocked(n: Int, seconds: Int) = segment(n).also {
        val pcr = seconds * 90_000L
        byteArrayOf(0x30, 7, 0x10, (pcr shr 25).toByte(), (pcr shr 17).toByte(), (pcr shr 9).toByte(), (pcr shr 1).toByte(), (pcr shl 7).toByte())
            .copyInto(it, 2 * 188 + 3)
    }

    @Test
    fun `hls - a server that restarted and catches up at once gets a new player, one that was behind doesn't`() {
        for (restarted in listOf(true, false)) {
            val first = AtomicLong(10)
            fun segment(n: Int) = clocked(n, if (n >= 13 && restarted) (n - 8) * 2 else n * 2)
            val server = rolling(first, ::segment)
            val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
            eventually("segments") { buf.end == 3 * 3_760L }
            first.set(8)
            server.polled(1)
            first.set(11)
            eventually("caught up") { buf.end == 4 * 3_760L }
            first.set(12)
            eventually("goes on") { buf.end == 5 * 3_760L }
            val out = ByteArrayOutputStream()
            var next: Long? = null
            val reader = thread(isDaemon = true) { next = buf.copyTo(out) { Long.MAX_VALUE } }
            if (restarted) {
                reader.join(5_000)
                assertEquals("the timestamps restart here", 3 * 3_760L, next)
                thread(isDaemon = true) { next = buf.copyTo(out, fromOffset = 3 * 3_760L) { Long.MAX_VALUE } }
            }
            eventually("read, with no other break") { out.size() == 5 * 3_760 }
            buf.close()
        }
    }

    @Test
    fun `hls - a server that restarted slightly lower is followed again once nothing new has come for a while`() {
        val first = AtomicLong(10)
        val server = rolling(first)
        val buf = buffer(server.url("/live.m3u8").toString()).apply { start() }
        eventually("segments") { buf.end == 3 * 3_760L }
        first.set(9)
        server.polled(1)
        assertEquals(3 * 3_760L, buf.end)
        now.addAndGet(7_000) // three target durations
        eventually("rejoined") { buf.end == 6 * 3_760L }
        first.set(10)
        eventually("goes on from there") { buf.end == 7 * 3_760L }
        assertFalse(buf.snapshot().ended)
        val out = ByteArrayOutputStream()
        assertEquals("the timestamps restart here", 3 * 3_760L, buf.copyTo(out) { Long.MAX_VALUE })
    }

    @Test
    fun `hls - a live player that runs dry twice is sent to libVLC, one behind live never`() {
        for (behind in listOf(false, true)) {
            events.clear()
            val first = AtomicLong(1)
            val server = serve { request ->
                if (!request.url.encodedPath.endsWith(".m3u8")) body(tsPackets(20))
                else body(("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:${first.get()}\n" +
                    (0..2).joinToString("") { "#EXTINF:1,\n$it.ts\n" }).toByteArray())
            }
            val buf = buffer(server.url("/live.m3u8").toString()).apply { start(); this.behind = behind }
            eventually("segments") { buf.end == 3 * 3_760L }
            val reader = thread { buf.copyTo(ByteArrayOutputStream()) { Long.MAX_VALUE } }
            now.addAndGet(5_000) // past the 3 s cushion
            Thread.sleep(500)
            assertEquals("once is a hiccup", 1, events.size)
            first.set(2)
            eventually("next segment") { buf.end == 4 * 3_760L }
            now.addAndGet(5_000)
            if (behind) Thread.sleep(500) else eventually("direct") { events.size == 2 }
            assertEquals(!behind, events.last() is TimeShiftBuffer.Event.Direct)
            buf.close()
            reader.join(5_000)
        }
    }
}
