package com.adagiostream.android.service.player

import com.adagiostream.android.util.DebugLogger
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import okio.buffer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Our connection to a live station, and the audio it delivered (beads_adagio-6ir). The only connection
 * while the station plays on the buffered path; libVLC reads it through [copyTo] and a pipe. Create one
 * per start and [close] it when the listener leaves the station or goes live; it is not reusable.
 *
 * Playing live, it holds in memory what the player hasn't read yet plus the player's cushion. After
 * [keep] it writes to a row of ~10 s files under [dir]: new audio is appended, and a file is deleted
 * once everything in it is older than the window, or sooner to stay under [maxBytes] (only a
 * high-bitrate video stream gets there: 120 s at 8 Mbps). Too little free space ends the capture.
 *
 * The server is untrusted: header (by OkHttp), playlist and probe sizes, redirects, probe time, waits and
 * stored bytes are bounded, and log lines are redacted.
 *
 * Threads: the capture runs on its own thread, where [onEvent] is called too; [copyTo] blocks its
 * caller's. [snapshot], [keep], [start] and [close] never block, so Main may call them.
 */
class TimeShiftBuffer(
    private val dir: File,
    client: OkHttpClient,
    val url: String,
    private val clock: () -> Long,
    private val bufferMs: Long,
    private val userAgent: String,
    private val retryDelayMs: Long = 2_000,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val maxMemoryBytes: Long = 4L * 1024 * 1024,
    private val maxUnreadBytes: Long = 32L * 1024 * 1024,
    private val freeBytes: () -> Long = { dir.usableSpace },
    private val onEvent: (Event) -> Unit = {},
) : AutoCloseable {

    sealed interface Event {
        /** The stream can be buffered, and its first audio is here. */
        data object Playable : Event

        /** Nothing we can buffer. Our connection is closed: libVLC must open the URL itself. */
        data class Direct(val reason: String) : Event

        /**
         * No connection, an error status or an empty body, before any audio. [icecastFull]: an Icecast
         * station answered without sending anything, as at its listener cap.
         */
        data class Failed(val icecastFull: Boolean) : Event

        /** An Icecast/Shoutcast station's in-band StreamTitle, taken out of the audio (parity-6kw). */
        data class Title(val text: String) : Event
    }

    /**
     * [edgeMs]: when the newest audio arrived, i.e. now while data is flowing. [ended]: nothing more will
     * arrive. [windowMs]: how far back from the edge a listener may be.
     */
    data class Snapshot(val ended: Boolean, val edgeMs: Long, val windowMs: Long = TimeShiftPolicy.WINDOW_MS)

    private class Chunk(val start: Long, val ms: Long, val bytes: ByteArray) { val end get() = start + bytes.size }
    private class Segment(val file: File, val start: Long, val startMs: Long)
    private class Mark(val offset: Long, val ms: Long)

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait/notify
    private val lock = Object() // guards memory, segments, marks, breaks, readTo, out and file deletion
    private val memory = ArrayDeque<Chunk>() // empty once files are written
    private val segments = ArrayDeque<Segment>()
    private val marks = ArrayDeque<Mark>()
    private val breaks = ArrayDeque<Long>()
    private var readTo = 0L
    private var out: FileOutputStream? = null

    /** Bytes captured so far. */
    @Volatile internal var end = 0L
        private set
    @Volatile private var lastByteMs = clock()
    /** Silence from the server longer than this counts as a drop. */
    @Volatile private var stallMs = STALL_S * 1000
    @Volatile private var receiving = false
    @Volatile private var kept = false
    @Volatile private var storageFull = false
    @Volatile private var windowMs = TimeShiftPolicy.WINDOW_MS
    @Volatile private var ended = false
    @Volatile private var closed = false
    @Volatile private var call: Call? = null
    private val disconnected = CountDownLatch(1)

    /** Paused or behind live: drops are retried after a pause, and the stream may run ahead of the player. */
    @Volatile var behind = false

    /** How old what is heard is while live: the player's buffer, or the first HLS segments if they are longer. */
    @Volatile var cushionMs = bufferMs
        private set

    private val client = client.newBuilder()
        .connectionPool(ConnectionPool(2, 1, TimeUnit.MINUTES)) // ours, so that it can be emptied
        .cookieJar(SessionCookies())
        .build()
    // As patient as libVLC with a server that is slow to answer the first time.
    private val firstClient = this.client.newBuilder().readTimeout(FIRST_ANSWER_S, TimeUnit.SECONDS).build()

    /** The name of libVLC's demuxer for this stream; null until the format is known. */
    @Volatile var demux: String? = null
        private set

    /** Another network: the connection is dropped on purpose, so this is no failure. */
    @Volatile private var moved = false

    // Written by the capture thread only.
    @Volatile private var hlsNext = -1L
    private var hlsPartial = 0L // bytes already stored of segment hlsNext
    private var breakNext = false
    private var wentBack = false // the playlist ended before hlsNext
    private var expectedClockMs: Long? = null // MPEG-TS: where the next segment should start
    private var isIcecast = false
    private var starvedAt = -1L // reader thread only, as is the next one
    private var starvations = 0

    fun snapshot(): Snapshot {
        val now = clock()
        return Snapshot(ended, if (storageFull) 0 else if (receiving && now - lastByteMs <= stallMs) now else lastByteMs, windowMs)
    }

    fun start() {
        if (closed) disconnected.countDown() else thread(name = "timeshift-capture") { run() }
    }

    /** From now on everything is kept, in files: the listener has paused. */
    fun keep() { kept = true }

    /**
     * The network changed: replaces the connection now, not when it is found dead after [STALL_S]. False when the
     * capture is over, so there is nothing to reconnect.
     */
    fun reconnect(): Boolean {
        if (ended || closed) return false
        synchronized(lock) {
            moved = true
            lock.notifyAll()
        }
        call?.cancel()
        return true
    }

    override fun close() {
        closed = true
        call?.cancel()
        thread(name = "timeshift-close") {
            synchronized(lock) {
                closeFile()
                memory.clear()
                dir.deleteRecursively()
                lock.notifyAll()
            }
        }
    }

    /** Waits (bounded) until a [close]d buffer has let go of its connection: many providers allow only one. */
    fun awaitDisconnected() { disconnected.await(3, TimeUnit.SECONDS) }

    // ---- capture -----------------------------------------------------------

    /** Retrying won't help: storage is full, or the broadcast is over. */
    private class GiveUp(val reason: String) : Exception(reason)
    private class NotBufferable(val reason: String) : Exception(reason)
    private class EmptyBody : IOException("empty body")

    private fun run() {
        var event: Event? = null
        var retriedAt = -1L
        try {
            while (!closed) {
                val startedMs = clock()
                var icecastFull = false
                try {
                    captureOnce()
                    log("stream ended")
                } catch (e: IOException) {
                    if (closed) break
                    log("capture error: ${e.javaClass.simpleName}") // OkHttp messages can quote the address
                    // libVLC may still cope with this server.
                    if (demux == null && !moved && (e is SSLHandshakeException || e is SSLPeerUnverifiedException || e is ProtocolException)) throw NotBufferable(e.javaClass.simpleName)
                    icecastFull = isIcecast && e is EmptyBody
                }
                receiving = false
                val onPurpose = moved
                moved = false
                if (onPurpose) {
                    client.connectionPool.evictAll() // on the old network
                } else if (demux == null) {
                    event = Event.Failed(icecastFull)
                    break
                }
                // One retry per drop. One that went on to receive real audio earns the next drop its own.
                if (!onPurpose && retriedAt >= 0 && end - retriedAt < MIN_RETRY_BYTES) break
                retriedAt = if (onPurpose) -1 else end
                if (demux == DEMUX_TS && hlsNext < 0) breakNext = true // its clock restarts with the connection
                // At once while live, as libVLC does, but never in a tight loop.
                if (!onPurpose && (behind || clock() - startedMs < retryDelayMs)) sleep(retryDelayMs)
            }
        } catch (e: NotBufferable) {
            event = Event.Direct(e.reason)
        } catch (e: GiveUp) {
            log("giving up: ${e.reason}")
        } catch (e: Exception) { // e.g. a URL OkHttp can't parse; never a crash
            log("giving up: ${e.javaClass.simpleName}") // the message can quote a piece of the URL
            if (demux == null) event = Event.Direct("unexpected ${e.javaClass.simpleName}")
        } finally {
            client.connectionPool.evictAll()
            disconnected.countDown()
            receiving = false
            ended = true
            log("capture over, $end bytes")
            synchronized(lock) {
                closeFile()
                lock.notifyAll()
            }
            if (!closed) event?.let(onEvent)
        }
    }

    private fun captureOnce() {
        get(url, first = true).use { response ->
            try { receive(response) } catch (e: NotBufferable) {
                call?.cancel() // a plain close() first waits for more of the stream, hoping to reuse the connection
                throw e
            }
        }
    }

    private fun receive(response: Response) {
        isIcecast = response.headers.names().any { it.startsWith("icy-", ignoreCase = true) }
        val body = response.body.source()
        // As iOS: the player gets the audio alone, the titles come to us.
        val interval = response.header("icy-metaint")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val source = interval?.let { IcyFilter(body, it) { title -> if (!closed) onEvent(Event.Title(title)) }.buffer() } ?: body
        if (identify(source, response.header("Content-Type"))) {
            captureHls(response.request.url, readPlaylist(source))
        } else {
            if (hlsNext >= 0) throw IOException("not a playlist any more")
            if (end == 0L && response.body.contentLength() in 1..MAX_FILE_BYTES) throw NotBufferable("a file, not a live stream")
            store(source)
        }
    }

    /** [first]: the station's own URL, requested exactly as libVLC 3.0.25 does (compared in a request log). */
    private fun get(url: String, first: Boolean = false): Response {
        val parsed = Request.Builder().url(url).build().url
        val request = Request.Builder().url(parsed)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .header("Accept-Language", "en_US")
        if (first) request.header("Range", "bytes=0-") // also stops OkHttp from asking for gzip
        if (first) request.header("Icy-MetaData", "1") // the station's titles, as iOS and libVLC's own http access
        // OkHttp ignores user:pass@ in a URL; libVLC sends it without waiting to be asked.
        if (parsed.username.isNotEmpty()) request.header("Authorization", Credentials.basic(parsed.username, parsed.password))
        val newCall = (if (demux == null) firstClient else client).newCall(request.build())
        call = newCall
        if (closed) throw IOException("closed")
        if (moved) throw IOException("the network changed")
        val response = newCall.execute()
        if (!response.isSuccessful) response.use {
            if (it.code in 300..399) throw NotBufferable("redirect to something that isn't http")
            // libVLC knows Digest; OkHttp doesn't.
            if (it.code == 401 && it.challenges().any { c -> c.scheme.equals("Digest", ignoreCase = true) }) throw NotBufferable("digest authentication")
            throw IOException("HTTP ${it.code}")
        }
        return response
    }

    /**
     * Reads, without consuming, until [source] shows what it is. True = an HLS playlist, false = audio we
     * can cut. [isSegment]: of a playlist, so it can't be another one.
     */
    private fun identify(source: BufferedSource, contentType: String?, isSegment: Boolean = false): Boolean {
        val reconnecting = demux != null
        var deadlineNs = 0L
        while (true) {
            val more = try {
                source.request(source.buffer.size + 1)
            } catch (e: SocketTimeoutException) {
                if (deadlineNs == 0L) throw e
                throw if (reconnecting) e else NotBufferable("format not recognised in time")
            }
            val now = System.nanoTime()
            if (deadlineNs == 0L) deadlineNs = now + PROBE_NS
            val head = source.buffer.snapshot(minOf(source.buffer.size, PROBE.toLong()).toInt()).toByteArray()
            if (head.isEmpty()) throw EmptyBody()
            if (!isSegment && String(head, 0, minOf(head.size, HLS_MAGIC.length), Charsets.ISO_8859_1) == HLS_MAGIC) return true
            val frame = frameStart(head, head.size)
            if (frame >= 0) {
                val found = demuxFor(head, frame)
                if (reconnecting && found != demux) throw IOException("another format")
                demux = found
                source.timeout().timeout(STALL_S, TimeUnit.SECONDS)
                return false
            }
            if (!more || head.size >= PROBE || now >= deadlineNs || isRefusedFormat(contentType, head)) {
                throw if (reconnecting) IOException("not audio any more") else NotBufferable("format can't be buffered")
            }
            source.timeout().timeout(deadlineNs - now, TimeUnit.NANOSECONDS)
        }
    }

    /** Appends everything from [source] until it ends. */
    private fun store(source: BufferedSource, onWrite: (Int) -> Unit = {}) {
        val buffer = ByteArray(CHUNK)
        while (!closed) {
            val n = source.read(buffer)
            if (n == -1) return
            append(buffer.copyOf(n))
            onWrite(n)
        }
    }

    private fun append(bytes: ByteArray) {
        val isFirst = end == 0L
        synchronized(lock) {
            if (closed) return
            val now = clock()
            // The app was frozen: what it missed can't be represented, so what was saved plays and then live rejoins (E9).
            if (kept && now - lastByteMs > stallMs + REJOIN_ALLOWANCE_MS) throw GiveUp("nothing ran for ${(now - lastByteMs) / 1000} s, keeping what was captured")
            if (breakNext && !isFirst) breaks += end
            breakNext = false
            val unread = end + bytes.size - readTo
            if (!behind && unread > maxUnreadBytes) throw NotBufferable("faster than real time, not a live stream")
            val chunk = Chunk(end, now, bytes)
            if (segments.isEmpty()) {
                memory += chunk
                // The reader's cushion stays: a player that dies in the first pause is reopened on it.
                val held = end + bytes.size - memory.first().start
                if (kept || unread > maxMemoryBytes) {
                    moveToFiles()
                } else {
                    var over = held - maxMemoryBytes
                    while (memory.size > 1 && memory.first().end <= readTo && (over > 0 || memory.first().ms < now - cushionMs)) {
                        over -= memory.removeFirst().bytes.size
                    }
                }
            } else {
                write(chunk)
            }
            if (marks.isEmpty() || now - marks.last().ms >= MARK_MS) marks += Mark(end, now)
            end += bytes.size
            val oldest = oldest()
            while (marks.size > 1 && marks[1].offset <= oldest) marks.removeFirst()
            while (breaks.isNotEmpty() && breaks.first() < oldest) breaks.removeFirst()
            lastByteMs = now
            receiving = true
            lock.notifyAll()
        }
        if (isFirst && !closed) onEvent(Event.Playable)
    }

    /** The first byte still kept. Holds [lock]. */
    private fun oldest() = segments.firstOrNull()?.start ?: memory.firstOrNull()?.start ?: end

    /** Holds [lock]. Without space: memory is enough while live, and a pause is a plain one (E17). */
    private fun moveToFiles() {
        if ((!dir.isDirectory && !dir.mkdirs()) || freeBytes() < MIN_FREE_BYTES) {
            if (!kept) return
            storageFull = true
            throw GiveUp("storage is full, nothing kept")
        }
        memory.forEach(::write)
        memory.clear()
    }

    /** Holds [lock]. */
    private fun write(chunk: Chunk) {
        try {
            if (segments.isEmpty() || chunk.ms - segments.last().startMs >= SEGMENT_MS || chunk.end - segments.last().start > maxBytes / SEGMENTS) {
                rotate(chunk)
            }
            out!!.write(chunk.bytes)
        } catch (e: IOException) {
            throw GiveUp("storage error, keeping what was captured: ${e.javaClass.simpleName}")
        }
    }

    /** Starts a new file at [chunk] and drops the oldest ones. Holds [lock]. */
    private fun rotate(chunk: Chunk) {
        closeFile()
        if (freeBytes() < MIN_FREE_BYTES) throw GiveUp("storage is full, keeping what was captured")
        val now = chunk.ms
        val segment = Segment(File(dir, chunk.start.toString()), chunk.start, now)
        out = FileOutputStream(segment.file)
        segments += segment
        val keepMs = TimeShiftPolicy.WINDOW_MS + cushionMs + MARGIN_MS
        while (segments.size > 1 && segments[1].startMs < now - keepMs) segments.removeFirst().file.delete()
        // Room for the new file too, so the total stays under the limit.
        while (segments.size > 1 && chunk.start - segments.first().start > maxBytes / SEGMENTS * (SEGMENTS - 1)) {
            segments.removeFirst().file.delete()
            // Resume two files in, so a reader at the far end isn't cut off by the next deletions.
            windowMs = minOf(windowMs, now - segments[minOf(2, segments.lastIndex)].startMs - cushionMs).coerceAtLeast(0)
        }
    }

    private fun readPlaylist(source: BufferedSource): HlsPlaylist {
        if (source.request(MAX_PLAYLIST)) throw NotBufferable("playlist too large")
        return parseHls(source.buffer.readUtf8())
    }

    /** Polls a live HLS playlist and stores its segments back to back. */
    private fun captureHls(firstUrl: HttpUrl, first: HlsPlaylist) {
        var playlistUrl = firstUrl
        var playlist = first
        fun resolve(uri: String) = playlistUrl.resolve(uri)?.toString() ?: throw NotBufferable("playlist entry is not http")
        fun load(url: String) = get(url).use { playlistUrl = it.request.url; readPlaylist(it.body.source()) }

        (playlist as? HlsPlaylist.Master)?.let { playlist = load(resolve(it.uri)) }
        while (!closed) {
            val media = playlist as? HlsPlaylist.Media ?: throw NotBufferable("this kind of HLS can't be buffered")
            if (hlsNext < 0 && media.ended) throw NotBufferable("a finished playlist, not a live stream")
            stallMs = 3 * media.targetMs
            fun stalled() = clock() - lastByteMs > stallMs
            val next = hlsNextSequence(media, hlsNext, stalled())
            val fresh = media.segments.drop((next - media.firstSequence).toInt().coerceAtLeast(0))
            if (media.segments.isNotEmpty() && media.firstSequence + media.segments.size < hlsNext) wentBack = true
            if (hlsNext < 0) cushionMs = maxOf(bufferMs, fresh.sumOf { it.durationMs })
            if (next != hlsNext) {
                hlsPartial = 0
                if (hlsNext >= 0 && demux == DEMUX_TS) breakNext = true // segments went missing
            }
            hlsNext = next
            for (segment in fresh) {
                if (closed) return
                if (segment.discontinuity && hlsPartial == 0L) breakNext = true
                get(resolve(segment.uri)).use { response ->
                    response.body.source().run {
                        if (demux == null) identify(this, response.header("Content-Type"), isSegment = true)
                        if (hlsPartial == 0L && demux == DEMUX_TS) {
                            val clockMs = clockOf(this)
                            val expected = expectedClockMs
                            // Back, and now caught up: a server that was only behind goes on with the same clock, a restarted one doesn't.
                            if (wentBack && clockMs != null && expected != null && abs(clockMs - expected) > media.targetMs) breakNext = true
                            wentBack = false
                            expectedClockMs = clockMs?.plus(segment.durationMs)
                        }
                        skip(hlsPartial) // a retry picks the segment up where it broke off
                        store(this) { hlsPartial += it }
                    }
                }
                hlsNext++
                hlsPartial = 0
            }
            if (media.ended) throw GiveUp("the broadcast is over")
            if (stalled()) throw IOException("playlist stalled")
            sleep((media.targetMs / 2).coerceAtLeast(500)) // [reconnect] ends it early
            playlist = load(playlistUrl.toString())
        }
    }

    /** The first clock value of an MPEG-TS segment, without consuming any of it. */
    private fun clockOf(segment: BufferedSource): Long? {
        val ahead = segment.peek()
        repeat(PROBE / TS_PACKET) {
            if (!ahead.request(TS_PACKET.toLong())) return null
            tsClockMs(ahead.readByteArray(TS_PACKET.toLong()))?.let { return it }
        }
        return null
    }

    private fun sleep(ms: Long) = synchronized(lock) { if (!closed && !moved) lock.wait(ms) }

    private fun closeFile() {
        try { out?.close() } catch (_: IOException) {}
        out = null
    }

    // ---- playback ----------------------------------------------------------

    /**
     * Writes the stream to [sink] and follows the capture: from the first whole frame after
     * [fromOffset], or after what arrived at [fromMs] (or the oldest kept). Returns the offset of a timestamp break
     * it reached, where a new player must go on; or null when the buffer is closed, a dead capture
     * has been read to its end, or no data has arrived for [maxIdleMs], i.e. the player is about to run dry.
     */
    fun copyTo(sink: OutputStream, fromMs: Long? = null, fromOffset: Long = 0, maxIdleMs: () -> Long): Long? {
        var position = fromOffset
        if (fromMs != null) position = synchronized(lock) {
            val mark = marks.lastOrNull { it.ms <= fromMs } ?: marks.firstOrNull() ?: return null
            maxOf(mark.offset, oldest()) // what followed the oldest mark may be gone already
        }
        // Stations cut in anywhere, and in a pipe libVLC knows the format only by how it begins.
        val probe = ByteArray(PROBE)
        var probed = 0
        while (probed < PROBE && position + probed < end) probed += read(position + probed, probe, probed, maxIdleMs).also { if (it < 0) return null }
        position += frameStart(probe, probed).coerceAtLeast(0)
        val start = position
        val buffer = ByteArray(CHUNK)
        while (true) {
            synchronized(lock) {
                readTo = position
                if (position > start && position in breaks) return position
            }
            val n = read(position, buffer, 0, maxIdleMs)
            if (n < 0) return null
            sink.write(buffer, 0, n)
            position += n
        }
    }

    /**
     * Reads at [position], up to the next break; -1 = see [copyTo]. At the edge it waits for the capture and then
     * returns 0: what arrived may begin with a break.
     */
    private fun read(position: Long, into: ByteArray, at: Int, maxIdleMs: () -> Long): Int {
        val (segment, segmentEnd) = synchronized(lock) {
            val waits = position >= end
            while (position >= end && !closed) {
                val idleMs = clock() - lastByteMs
                if (ended || idleMs >= maxIdleMs()) return -1
                if (idleMs >= cushionMs) countStarvation(position)
                lock.wait(WAIT_MS)
            }
            if (closed) return -1
            if (waits) return 0
            val limit = breaks.firstOrNull { it > position } ?: end
            memory.lastOrNull { it.start <= position }?.let {
                val n = minOf((into.size - at).toLong(), it.end - position, limit - position).toInt()
                it.bytes.copyInto(into, at, (position - it.start).toInt(), (position - it.start).toInt() + n)
                return n
            }
            val i = segments.indexOfLast { it.start <= position }
            if (i < 0) return -1 // rolled past the reader
            segments[i] to minOf(segments.getOrNull(i + 1)?.start ?: end, limit)
        }
        return try {
            RandomAccessFile(segment.file, "r").use {
                it.seek(position - segment.start)
                it.read(into, at, minOf((into.size - at).toLong(), segmentEnd - position).toInt())
            }
        } catch (e: IOException) {
            log("read error: ${e.javaClass.simpleName}")
            -1
        }
    }

    /** Live HLS whose player ran dry twice does better with libVLC, which handles its own requests. */
    private fun countStarvation(position: Long) {
        if (behind || hlsNext < 0 || starvedAt == position) return
        starvedAt = position
        if (++starvations == 2) onEvent(Event.Direct("HLS starved twice"))
    }

    private fun log(message: String) =
        DebugLogger.log("TimeShift: $message", DebugLogger.Category.TIMESHIFT)

    /** In memory, for this station only: the login or session cookie a redirect sets. */
    private class SessionCookies : CookieJar {
        private val cookies = ArrayDeque<Cookie>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = synchronized(this) {
            for (new in cookies) {
                this.cookies.removeAll { it.name == new.name && it.domain == new.domain && it.path == new.path }
                this.cookies += new
            }
            while (this.cookies.size > MAX_COOKIES) this.cookies.removeFirst()
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            synchronized(this) { cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) } }
    }

    private companion object {
        const val CHUNK = 32 * 1024
        const val PROBE = 64 * 1024
        const val PROBE_NS = 5_000_000_000L
        const val FIRST_ANSWER_S = 60L
        const val STALL_S = 10L
        /** Longer than a drop, a retry and its answer take: a gap past the stall and this is a frozen app. As iOS. */
        const val REJOIN_ALLOWANCE_MS = 35_000L
        const val SEGMENT_MS = 10_000L
        const val MARK_MS = 100L
        /** Kept past the window and cushion so a reader exactly 120 s back is never cut off. */
        const val MARGIN_MS = 10_000L
        /** [maxBytes] is split into this many files at least. */
        const val SEGMENTS = 16
        const val MIN_FREE_BYTES = 64L * 1024 * 1024
        const val MIN_RETRY_BYTES = 4_096L
        const val MAX_FILE_BYTES = 1L shl 30
        const val WAIT_MS = 200L
        const val MAX_PLAYLIST = 1024L * 1024
        const val MAX_COOKIES = 50
        const val HLS_MAGIC = "#EXTM3U"
    }
}
