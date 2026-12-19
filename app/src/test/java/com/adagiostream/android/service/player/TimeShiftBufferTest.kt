package com.adagiostream.android.service.player

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** beads_adagio-6ir: the rolling capture, over real sockets and files. Time is faked through the clock. */
class TimeShiftBufferTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = AtomicLong(1_000_000)
    private lateinit var dir: File
    private val closeables = mutableListOf<AutoCloseable>()

    @Before fun setUp() { dir = File(tmp.root, "timeshift/one") }

    @After fun tearDown() { closeables.forEach { runCatching { it.close() } } }

    /** A live server: each accepted connection is handed to [onConnect]. */
    private class LiveServer : AutoCloseable {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val sockets: MutableList<Socket> = Collections.synchronizedList(mutableListOf())
        val url = "http://127.0.0.1:${server.localPort}/live"
        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    val reader = s.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    s.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Type: audio/mpeg\r\n\r\n".toByteArray())
                    sockets += s
                }
            }
        }
        fun send(bytes: ByteArray) = sockets.last().getOutputStream().run { write(bytes); flush() }
        override fun close() { server.close(); sockets.forEach { it.close() } }
    }

    private fun buffer(url: String, minFreeBytes: Long = 0) =
        TimeShiftBuffer(dir, OkHttpClient(), url, now::get, retryDelayMs = 50, minFreeBytes = minFreeBytes).also { closeables += it }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    /** Sends one second of "audio" per fake second, waiting for each to be captured. */
    private fun LiveServer.stream(buf: TimeShiftBuffer, seconds: Int, chunk: ByteArray = mp3Frames(10)) = repeat(seconds) {
        val before = buf.snapshot().bytes
        send(chunk)
        eventually("second $it") { buf.snapshot().bytes == before + chunk.size }
        now.addAndGet(1_000)
    }

    private fun drain(buf: TimeShiftBuffer, fromMs: Long) =
        ByteArrayOutputStream().also { buf.copyTo(it, fromMs) { Long.MAX_VALUE } }.toByteArray()

    @Test
    fun `plays back from the start, then keeps following the live stream`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        live.stream(buf, 3)
        assertTrue(buf.snapshot().playable)

        val out = ByteArrayOutputStream()
        val reader = thread { buf.copyTo(out, 0) { Long.MAX_VALUE } }
        eventually("catch up") { out.size() == 3 * 4170 }
        live.stream(buf, 2) // continuation capture: still flowing to the same reader
        eventually("follow") { out.size() == 5 * 4170 }
        buf.close()
        reader.join(5_000)
        assertFalse(reader.isAlive)
        assertArrayEquals(mp3Frames(50), out.toByteArray())
    }

    @Test
    fun `rolls - keeps 120 s, deletes older files and restarts on a whole frame`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        // 3 bytes of a cut frame first, so every offset in the buffer is off the frame grid.
        live.send(byteArrayOf(1, 2, 3) + mp3Frames(1))
        eventually("head") { buf.snapshot().bytes == 420L }
        val start = now.get()
        live.stream(buf, 300)
        val onDisk = dir.listFiles()!!.sumOf { it.length() }
        assertTrue("on disk: $onDisk", onDisk in 120L * 4170..150L * 4170)

        live.sockets.last().close()
        live.server.close()
        eventually("end") { buf.snapshot().ended }
        val tail = drain(buf, fromMs = start + 180_000)
        assertEquals(0, frameStart(tail, tail.size))
        assertEquals(120.0 * 4170, tail.size.toDouble(), 4170.0)
    }

    @Test
    fun `a drop is retried once into the same buffer, a second drop freezes it`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        live.stream(buf, 3)
        live.sockets.last().close()
        eventually("reconnect") { live.sockets.size == 2 }
        live.stream(buf, 2)
        assertFalse(buf.snapshot().ended)
        val edge = now.get() - 1_000
        live.sockets.last().close()
        eventually("freeze") { buf.snapshot().ended }
        now.addAndGet(60_000)
        assertEquals("the edge stays at the last captured byte", edge, buf.snapshot().edgeMs)
        assertEquals(2, live.sockets.size)
        assertArrayEquals(mp3Frames(50), drain(buf, 0))
    }

    @Test
    fun `a reader starved longer than its idle limit ends instead of playing silence`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        live.stream(buf, 2)
        val out = ByteArrayOutputStream()
        val reader = thread { buf.copyTo(out, 0) { 5_000 } }
        eventually("drain") { out.size() == 2 * 4170 }
        Thread.sleep(50)
        assertTrue(reader.isAlive)
        now.addAndGet(10_000)
        reader.join(5_000)
        assertFalse(reader.isAlive)
    }

    @Test
    fun `an unsupported format ends without a retry`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        live.send("OggS".toByteArray() + ByteArray(80_000) { (it % 100).toByte() })
        eventually("give up") { buf.snapshot().ended }
        assertFalse(buf.snapshot().playable)
        Thread.sleep(150)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `full storage means no buffer and no request`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url, minFreeBytes = Long.MAX_VALUE).apply { start() }
        eventually("end") { buf.snapshot().ended }
        assertEquals(0L, buf.snapshot().bytes)
        assertEquals(0, live.sockets.size)
    }

    @Test
    fun `close drops the connection, ends the reader and deletes the files`() {
        val live = LiveServer().also { closeables += it }
        val buf = buffer(live.url).apply { start() }
        eventually("connect") { live.sockets.size == 1 }
        live.stream(buf, 2)
        val reader = thread { buf.copyTo(ByteArrayOutputStream(), 0) { Long.MAX_VALUE } }
        assertTrue(dir.exists())
        buf.close()
        reader.join(5_000)
        assertFalse(reader.isAlive)
        eventually("delete") { !dir.exists() }
        assertEquals("server sees the disconnect", -1, live.sockets.last().getInputStream().read())
    }

    @Test
    fun `closed before it started never connects`() {
        val live = LiveServer().also { closeables += it }
        buffer(live.url).apply { close(); start() }
        Thread.sleep(100)
        assertEquals(0, live.sockets.size)
        assertFalse(dir.exists())
    }

    @Test
    fun `credentials in the URL are sent as basic auth`() {
        val server = MockWebServer().apply { enqueue(MockResponse.Builder().code(404).build()); start() }.also { closeables += it }
        buffer("http://me:pw@${server.hostName}:${server.port}/s").start()
        assertEquals("Basic bWU6cHc=", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun `hls - follows the live playlist and stores segments back to back`() {
        val segment = { i: Int -> tsPackets(20).also { it[5] = i.toByte() } }
        val first = AtomicLong(10)
        val server = MockWebServer().also { closeables += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = when {
                    path.endsWith("master.m3u8") -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nsub/media.m3u8\n".toByteArray()
                    path.endsWith("sub/media.m3u8") -> {
                        val f = first.get()
                        val ended = if (f == 12L) "#EXT-X-ENDLIST\n" else ""
                        ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$f\n" +
                            (f until f + 5).joinToString("") { "#EXTINF:1,\n$it.ts\n" } + ended).toByteArray()
                            .also { if (f < 12) first.incrementAndGet() }
                    }
                    else -> segment(path.substringAfterLast('/').removeSuffix(".ts").toInt())
                }
                return MockResponse.Builder().body(Buffer().write(body)).build()
            }
        }
        server.start()
        val buf = buffer(server.url("/live/master.m3u8").toString()).apply { start() }
        eventually("end") { buf.snapshot().ended }
        // Starts three segments back (12), then 15 and 16 as the playlist moves on.
        assertArrayEquals((12..16).map(segment).reduce(ByteArray::plus), drain(buf, 0))
        assertEquals(3_000L, buf.prerollMs)
    }
}
