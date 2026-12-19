package com.adagiostream.android.service.player

import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlin.concurrent.thread

/**
 * One capture of a live stream into a rolling window on disk (beads_adagio-6ir). Create one per
 * pause and [close] it when the listener goes live; it is not reusable.
 *
 * The window is a row of ~10 s files under [dir]: new audio is appended, and a file is deleted once
 * everything in it is older than the window, or sooner to stay under [maxBytes] (only a high-bitrate
 * video stream gets there: 120 s at 8 Mbps). Too little free space freezes the buffer. [copyTo] reads
 * from any point in the window and then follows the capture, so playback never reaches the end of a
 * file and stays the same time behind live.
 *
 * Threads: the capture runs on its own thread; [copyTo] blocks its caller's. [snapshot], [start] and
 * [close] never block, so Main may call them.
 */
class TimeShiftBuffer(
    private val dir: File,
    private val client: OkHttpClient,
    private val url: String,
    private val clock: () -> Long,
    private val retryDelayMs: Long = 2_000,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val freeBytes: () -> Long = { dir.usableSpace },
) : AutoCloseable {

    /**
     * [edgeMs]: when the newest audio arrived, i.e. now while data is flowing. [ended]: nothing more will
     * arrive. [windowMs]: how far back from the edge audio is kept.
     */
    data class Snapshot(
        val bytes: Long, val playable: Boolean, val ended: Boolean, val edgeMs: Long,
        val windowMs: Long = TimeShiftPolicy.WINDOW_MS,
    )

    private class Segment(val file: File, val start: Long, val startMs: Long)
    private class Mark(val offset: Long, val ms: Long)

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait/notify
    private val lock = Object() // guards segments, marks, out and file deletion
    private val segments = ArrayDeque<Segment>()
    private val marks = ArrayDeque<Mark>()
    private var out: FileOutputStream? = null

    @Volatile private var end = 0L
    @Volatile private var lastByteMs = 0L
    @Volatile private var receiving = false
    @Volatile private var playable = false
    @Volatile private var windowMs = TimeShiftPolicy.WINDOW_MS
    @Volatile private var ended = false
    @Volatile private var closed = false
    @Volatile private var call: Call? = null

    /** Audio already older than the capture when it began (HLS starts a few segments back). */
    @Volatile var prerollMs = 0L
        private set

    // Capture thread only.
    private var head: ByteArray? = ByteArray(0) // bytes so far, until a frame is found
    private var hlsNext = -1L
    private var hlsPartial = 0L // bytes already stored of segment hlsNext

    fun snapshot() = Snapshot(end, playable, ended, if (receiving) clock() else lastByteMs, windowMs)

    fun start() {
        if (!closed) thread(name = "timeshift-capture") { run() }
    }

    override fun close() {
        closed = true
        call?.cancel()
        thread(name = "timeshift-close") {
            synchronized(lock) {
                closeFile()
                dir.deleteRecursively()
                lock.notifyAll()
            }
        }
    }

    // ---- capture -----------------------------------------------------------

    /** Not worth a retry: no space, or a format that can't be stored. */
    private class GiveUp(message: String) : Exception(message)

    private fun run() {
        try {
            if (synchronized(lock) { !closed && (!dir.mkdirs() || freeBytes() < MIN_FREE_BYTES) }) {
                log("not capturing, storage is full")
                return
            }
            var retried = false
            while (!closed) {
                val startedMs = clock()
                try {
                    captureOnce()
                    log("stream ended")
                } catch (e: IOException) {
                    if (!closed) log("capture error: ${e.message}")
                }
                receiving = false
                // One retry per drop; a connection that lasted counts as a new drop.
                if (retried && clock() - startedMs < STABLE_MS) return
                retried = true
                sleep(retryDelayMs)
            }
        } catch (e: Exception) { // GiveUp, or e.g. a URL OkHttp can't parse: no buffer, never a crash
            log("giving up: ${e.message}")
        } finally {
            receiving = false
            ended = true
            log("capture over, $end bytes")
            synchronized(lock) {
                closeFile()
                lock.notifyAll()
            }
        }
    }

    private fun captureOnce() {
        get(url).use { response ->
            val source = response.body.source()
            if (source.request(HLS_MAGIC.size.toLong()) && source.rangeEquals(0, HLS_MAGIC)) {
                captureHls(response.request.url, readPlaylist(source))
            } else {
                store(source)
            }
        }
    }

    private fun get(url: String): Response {
        val request = Request.Builder().url(url).apply {
            val http = runCatching { build().url }.getOrNull()
            // OkHttp ignores user:pass@ in a URL; libVLC, which plays the same URL, doesn't.
            if (http != null && http.username.isNotEmpty()) header("Authorization", Credentials.basic(http.username, http.password))
        }.build()
        val newCall = client.newCall(request)
        call = newCall
        if (closed) throw IOException("closed")
        val response = newCall.execute()
        if (!response.isSuccessful) response.use { throw IOException("HTTP ${it.code}") }
        return response
    }

    /** Appends everything from [source] until it ends. */
    private fun store(source: BufferedSource, onWrite: (Int) -> Unit = {}) {
        val buffer = ByteArray(CHUNK)
        while (!closed) {
            val n = source.read(buffer)
            if (n == -1) return
            append(buffer, n)
            onWrite(n)
            receiving = true
        }
    }

    private fun append(bytes: ByteArray, n: Int) {
        head?.let { findFrame(it + bytes.copyOf(n)) }
        val now = clock()
        synchronized(lock) {
            if (closed) return
            try {
                if (segments.isEmpty() || now - segments.last().startMs >= SEGMENT_MS || end + n - segments.last().start > maxBytes / SEGMENTS) {
                    rotate(now)
                }
                out!!.write(bytes, 0, n)
            } catch (e: IOException) {
                throw GiveUp("storage error, keeping what was captured: ${e.message}")
            }
            if (marks.isEmpty() || now - marks.last().ms >= MARK_MS) marks += Mark(end, now)
            end += n
            lastByteMs = now
            lock.notifyAll()
        }
    }

    /** Starts a new file and drops the oldest ones. Holds [lock]. */
    private fun rotate(now: Long) {
        closeFile()
        if (freeBytes() < MIN_FREE_BYTES) throw GiveUp("storage is full, keeping what was captured")
        val segment = Segment(File(dir, end.toString()), end, now)
        out = FileOutputStream(segment.file)
        segments += segment
        while (segments.size > 1 && segments[1].startMs < now - TimeShiftPolicy.WINDOW_MS - MARGIN_MS) segments.removeFirst().file.delete()
        // Room for the new file too, so the total stays under the limit.
        while (segments.size > 1 && end - segments.first().start > maxBytes / SEGMENTS * (SEGMENTS - 1)) {
            segments.removeFirst().file.delete()
            // Resume two files in, so a reader at the far end isn't cut off by the next deletions.
            windowMs = minOf(windowMs, now - segments[minOf(2, segments.lastIndex)].startMs)
        }
        while (marks.isNotEmpty() && marks.first().offset < segments.first().start) marks.removeFirst()
    }

    private fun findFrame(bytes: ByteArray) {
        playable = frameStart(bytes, bytes.size) >= 0
        head = bytes.takeIf { !playable }
        if (!playable && bytes.size > PROBE) throw GiveUp("format can't be buffered")
    }

    private fun readPlaylist(source: BufferedSource): HlsPlaylist {
        if (source.request(MAX_PLAYLIST)) throw GiveUp("playlist too large")
        return parseHls(source.buffer.readUtf8())
    }

    /** Polls a live HLS playlist and stores its segments back to back. */
    private fun captureHls(firstUrl: HttpUrl, first: HlsPlaylist) {
        var playlistUrl = firstUrl
        var playlist = first
        fun resolve(uri: String) = playlistUrl.resolve(uri)?.toString() ?: throw GiveUp("playlist entry is not http")
        fun load(url: String) = get(url).use { playlistUrl = it.request.url; readPlaylist(it.body.source()) }

        (playlist as? HlsPlaylist.Master)?.let { playlist = load(resolve(it.uri)) }
        while (!closed) {
            val media = playlist as? HlsPlaylist.Media ?: throw GiveUp("this kind of HLS can't be buffered")
            val next = hlsNextSequence(media, hlsNext)
            if (next != hlsNext) hlsPartial = 0
            val fresh = media.segments.drop((next - media.firstSequence).toInt())
            if (hlsNext < 0) prerollMs = fresh.sumOf { it.durationMs }
            hlsNext = next
            for (segment in fresh) {
                if (closed) return
                get(resolve(segment.uri)).use { response ->
                    response.body.source().run {
                        skip(hlsPartial) // a retry picks the segment up where it broke off
                        store(this) { hlsPartial += it }
                    }
                }
                hlsNext++
                hlsPartial = 0
            }
            if (media.ended) return
            if (clock() - lastByteMs > 3 * media.targetMs) throw IOException("playlist stalled")
            sleep((media.targetMs / 2).coerceAtLeast(500))
            playlist = load(playlistUrl.toString())
        }
    }

    private fun sleep(ms: Long) = synchronized(lock) { if (!closed) lock.wait(ms) }

    private fun closeFile() {
        try { out?.close() } catch (_: IOException) {}
        out = null
    }

    // ---- playback ----------------------------------------------------------

    /**
     * Writes the stream to [sink] from the first whole frame that arrived at [fromMs] (or the oldest
     * kept), then follows the capture. Returns when the buffer is closed, when a dead capture has been
     * read to its end, or when no data has arrived for [maxIdleMs], i.e. the player is about to run dry.
     */
    fun copyTo(sink: OutputStream, fromMs: Long, maxIdleMs: () -> Long) {
        var position = synchronized(lock) { (marks.lastOrNull { it.ms <= fromMs } ?: marks.firstOrNull())?.offset } ?: return
        val probe = ByteArray(PROBE)
        var probed = 0
        while (probed < PROBE && position + probed < end) probed += read(position + probed, probe, probed, maxIdleMs).also { if (it < 0) return }
        position += frameStart(probe, probed).coerceAtLeast(0)
        val buffer = ByteArray(CHUNK)
        while (true) {
            val n = read(position, buffer, 0, maxIdleMs)
            if (n < 0) return
            sink.write(buffer, 0, n)
            position += n
        }
    }

    /** Reads at [position], waiting for the capture if it is at the edge; -1 = see [copyTo]. */
    private fun read(position: Long, into: ByteArray, at: Int, maxIdleMs: () -> Long): Int {
        val (segment, segmentEnd) = synchronized(lock) {
            while (position >= end && !closed) {
                if (ended || clock() - lastByteMs >= maxIdleMs()) return -1
                lock.wait(WAIT_MS)
            }
            val i = segments.indexOfLast { it.start <= position }
            if (closed || i < 0) return -1 // i < 0: rolled past the reader
            segments[i] to (segments.getOrNull(i + 1)?.start ?: end)
        }
        return try {
            RandomAccessFile(segment.file, "r").use {
                it.seek(position - segment.start)
                it.read(into, at, minOf((into.size - at).toLong(), segmentEnd - position).toInt())
            }
        } catch (e: IOException) {
            log("read error: ${e.message}")
            -1
        }
    }

    private fun log(message: String) =
        DebugLogger.log("TimeShift: ${UrlSanitizer.redact(message)}", DebugLogger.Category.TIMESHIFT)

    private companion object {
        const val CHUNK = 32 * 1024
        const val PROBE = 64 * 1024
        const val SEGMENT_MS = 10_000L
        const val MARK_MS = 100L
        /** Kept past the window so a reader exactly 120 s back is never cut off. */
        const val MARGIN_MS = 5_000L
        /** [maxBytes] is split into this many files at least. */
        const val SEGMENTS = 16
        const val MIN_FREE_BYTES = 64L * 1024 * 1024
        const val STABLE_MS = 30_000L
        const val WAIT_MS = 200L
        const val MAX_PLAYLIST = 1024L * 1024
        val HLS_MAGIC = "#EXTM3U".encodeUtf8()
    }
}
