package com.adagiostream.android.service.player

import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * beads_adagio-ir7.16 / te9: a station's streamURL may itself be a remote .m3u whose
 * `#EXTVLCOPT:` lines libVLC attaches to the sub-item. Can that re-enable video
 * decode past [VlcFactory]'s `--no-video`? On libVLC 3.7.8, no:
 *
 * 1. A bare [MediaPlayer] given the playlist only parses it into sub-items and ends
 *    (also true on 4.0.0-eap24). [VLCPlayerWrapper] therefore plays the first
 *    entry itself (te9); the production tests drive that real path.
 * 2. A sub-item inherits the parent's `:no-video`, which beats `#EXTVLCOPT:video`.
 *    The wrapper no longer plays the sub-item anyway: it plays a fresh Media of the
 *    entry's URI with only the app's options (dr2, because of `sub-file` below).
 *
 * The control shows the threat is real: with no `:no-video` on the parent, the
 * playlist's `#EXTVLCOPT:video` does decode video. Playlist options libVLC marks
 * unsafe (`sout`, `demuxdump`, `input-slave`) are dropped; safe `sub-file` is not,
 * and opens a local file. Each of those tests has an app-added control.
 *
 * Fixture and `decodedVideo` caveats: see [VlcAudioOnlyTest]. Served over loopback
 * HTTP so the playlist arrives the way a remote one does.
 */
@RunWith(AndroidJUnit4::class)
class VlcNestedPlaylistTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val cache get() = instr.targetContext.cacheDir
    private val files = Collections.synchronizedMap(mutableMapOf<String, ByteArray>())
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var server: ServerSocket
    private lateinit var libVLC: LibVLC
    private val base get() = "http://127.0.0.1:${server.localPort}"

    @Before
    fun setUp() {
        // Loopback only. Not getLoopbackAddress(): on Android that is ::1, and [base] is 127.0.0.1.
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        files["/clip.mp4"] = instr.context.assets.open("video-av-fixture.mp4").use { it.readBytes() }
        files["/video.m3u"] = playlist("video")
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
        // As VLCPlayerWrapper.buildLibVLC.
        libVLC = VlcFactory.libVLC(instr.targetContext, listOf("--clock-synchro=0", "--no-audio-time-stretch"))
    }

    @After
    fun tearDown() {
        server.close()
        if (::libVLC.isInitialized) libVLC.release()
    }

    /**
     * te9: the real [VLCPlayerWrapper.play] -> doPlay -> EndReached -> playFirstSubItem
     * path plays the playlist's entry, with no video despite `#EXTVLCOPT:video`.
     */
    @Test
    fun productionPlayerPlaysPlaylistEntryWithoutVideo() {
        lateinit var wrapper: VLCPlayerWrapper
        val surfaceTexture = SurfaceTexture(false).apply { setDefaultBufferSize(64, 48) }
        instr.runOnMainSync { wrapper = VLCPlayerWrapper(instr.targetContext, 1, CastManager(instr.targetContext)) }
        // A real surface so a vout can open; else decodedVideo stays 0 even when video decodes.
        wrapper.attachTestVout(surfaceTexture)
        instr.runOnMainSync { wrapper.play(Channel(id = "te9", name = "te9", streamURL = "$base/video.m3u", group = "test")) }
        val states = Collections.synchronizedList(mutableListOf<String>())
        var stats: IMedia.Stats? = null
        try {
            var firstAudioAt = 0L
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                wrapper.playbackState.value.toString().let { if (states.lastOrNull() != it) states += it }
                wrapper.testMediaStats()?.let { stats = it }
                if (firstAudioAt == 0L && (stats?.decodedAudio ?: 0) > 0) firstAudioAt = SystemClock.elapsedRealtime()
                // 2 s past first audio is ample for 10 fps video to decode
                if (firstAudioAt > 0 && SystemClock.elapsedRealtime() - firstAudioAt > 2_000) break
                if (wrapper.playbackState.value is PlaybackState.Error) break
                SystemClock.sleep(100)
            }
            val s = stats
            val diag = "states=${states.toList()} decodedAudio=${s?.decodedAudio} decodedVideo=${s?.decodedVideo} " +
                "displayedPictures=${s?.displayedPictures} requests=${requests.toList()}"
            Log.i(TAG, diag)
            assertTrue("the entry must be fetched; $diag", requests.any { "/clip.mp4" in it })
            assertTrue("audio must decode; $diag", (s?.decodedAudio ?: 0) > 0)
            assertEquals("video must not decode; $diag", 0, s!!.decodedVideo)
            assertTrue("must reach Playing, never Error; $diag", "Playing" in states && states.none { it.startsWith("Error") })
        } finally {
            instr.runOnMainSync { wrapper.stop() }
            wrapper.attachTestVout(null)
            instr.runOnMainSync { wrapper.release() }
            surfaceTexture.release()
        }
    }

    /**
     * te9 security: a remote playlist must not make the app open a local file (or an
     * `fd://` descriptor). The entry is a real, playable app file, so if the scheme
     * check is removed it plays and this fails.
     */
    @Test
    fun productionPlayerRefusesPlaylistEntryThatIsALocalFile() {
        val local = File(cache, "te9-local.mp4").apply { writeBytes(files.getValue("/clip.mp4")) }
        files["/local.m3u"] = "#EXTM3U\n#EXTINF:-1,local\nfile://${local.absolutePath}\n".toByteArray()
        lateinit var wrapper: VLCPlayerWrapper
        instr.runOnMainSync {
            wrapper = VLCPlayerWrapper(instr.targetContext, 1, CastManager(instr.targetContext))
            wrapper.play(Channel(id = "te9-file", name = "te9-file", streamURL = "$base/local.m3u", group = "test"))
        }
        val states = Collections.synchronizedList(mutableListOf<String>())
        var decodedAudio = 0
        try {
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            var errorAt = 0L
            while (SystemClock.elapsedRealtime() < deadline) {
                wrapper.playbackState.value.toString().let { if (states.lastOrNull() != it) states += it }
                wrapper.testMediaStats()?.let { decodedAudio = maxOf(decodedAudio, it.decodedAudio) }
                if (errorAt == 0L && wrapper.playbackState.value is PlaybackState.Error) errorAt = SystemClock.elapsedRealtime()
                // Keep watching 2 s past Error: a late open of the file would show up as decoded audio.
                if (errorAt > 0 && SystemClock.elapsedRealtime() - errorAt > 2_000) break
                SystemClock.sleep(100)
            }
            val diag = "states=${states.toList()} decodedAudio=$decodedAudio requests=${requests.toList()}"
            Log.i(TAG, diag)
            assertTrue("positive control: the playlist must be fetched; $diag", requests.any { "/local.m3u" in it })
            assertEquals("the local file must never be opened; $diag", 0, decodedAudio)
            assertTrue("must end in Error; $diag", wrapper.playbackState.value is PlaybackState.Error)
        } finally {
            instr.runOnMainSync {
                wrapper.stop()
                wrapper.release()
            }
            local.delete()
        }
    }

    /** Why te9 was needed: a bare player stops after parsing; the app must play the sub-item itself. */
    @Test
    fun bareMediaPlayerParsesRemotePlaylistButNeverPlaysItsEntry() {
        val parent = radioMedia("$base/video.m3u")
        try {
            val (s, diag) = play(parent) { "EndReached" in it || "EncounteredError" in it }
            val subs = parent.subItems()
            val count = try { subs.count } finally { subs.release() }
            assertEquals("the playlist must be parsed into one sub-item; $diag", 1, count)
            assertTrue("player must reach EndReached; $diag", "EndReached" in diag)
            assertFalse("the entry must never be fetched; $diag", requests.any { "/clip.mp4" in it })
            assertEquals("nothing may decode; $diag", 0, s?.decodedAudio ?: 0)
            assertEquals("nothing may decode; $diag", 0, s?.decodedVideo ?: 0)
        } finally {
            parent.release()
        }
    }

    @Test
    fun parentNoVideoOverridesExtvlcoptVideoOnSubItem() {
        val (s, diag) = playFirstSubItem(radioMedia("$base/video.m3u"))
        assertTrue("audio must decode; $diag", (s?.decodedAudio ?: 0) > 0)
        assertTrue("positive control: the entry must be fetched; $diag", requests.any { "/clip.mp4" in it })
        assertEquals("video must not decode; $diag", 0, s!!.decodedVideo)
    }

    @Test
    fun controlExtvlcoptVideoDecodesVideoWithoutParentNoVideo() {
        val (s, diag) = playFirstSubItem(radioMedia("$base/video.m3u", noVideo = false))
        assertTrue("audio must decode; $diag", (s?.decodedAudio ?: 0) > 0)
        assertTrue("#EXTVLCOPT:video must reach the sub-item, else the guard above is vacuous; $diag", s!!.decodedVideo > 0)
    }

    @Test
    fun playlistCannotInjectFileWritingOptions() {
        val sout = File(cache, "ir716-sout.ts")
        val dump = File(cache, "ir716-dump.bin")
        // Stale artifacts from an earlier (killed) run would fail or mask the checks below.
        sout.delete(); dump.delete()
        // input-record-path is not covered: it writes nothing without a record action, so it can't fail here.
        val writers = listOf(
            listOf("sout=#std{access=file,mux=ts,dst=${sout.absolutePath}}"),
            listOf("demux=dump", "demuxdump-file=${dump.absolutePath}"),
        )
        try {
            writers.forEachIndexed { i, opts ->
                files["/w$i.m3u"] = playlist(*opts.toTypedArray())
                val (s, diag) = playFirstSubItem(Media(libVLC, Uri.parse("$base/w$i.m3u")))
                assertTrue("$opts must be ignored and the entry play normally; $diag", (s?.decodedAudio ?: 0) > 0)
            }
            assertFalse("sout wrote a file", sout.exists())
            assertFalse("demuxdump wrote a file", dump.exists())

            // Control: the same sout from the (trusted) app does write, so the check above can fail.
            val trusted = Media(libVLC, Uri.parse("$base/clip.mp4")).apply { addOption(":${writers[0][0]}") }
            try {
                play(trusted) { sout.length() > 0 || "EndReached" in it }
            } finally {
                trusted.release()
            }
            assertTrue("control: app-added :sout must write ${sout.name}", sout.length() > 0)
        } finally {
            sout.delete(); dump.delete()
        }
    }

    /**
     * dr2 probe: which `#EXTVLCOPT:` options can make libVLC open a local file through an
     * allowed http entry? Only options VLC 3.0.x marks `change_safe()` survive untrusted
     * input (src/misc/variables.c var_OptionParse). Of those, only `sub-file` takes a path
     * (src/libvlc-module.c), and vlc_path2uri makes `fd://N` a relative path, so no fd.
     * `input-slave` takes URIs (file://, fd://) but is not safe.
     *
     * Detection: the file is a valid SRT, so an SPU track appears iff libVLC opened it.
     * Control per option: added by the app (trusted), the same option does load it.
     * This plays the inherited sub-item as-is, so it pins libVLC's behaviour, not the
     * app's; [productionPlayerIgnoresPlaylistSubFile] is the app-level guard.
     */
    @Test
    fun extvlcoptSubFileOpensLocalFileButInputSlaveIsDropped() {
        val srt = File(cache, "dr2.srt").apply { writeText(SRT) }
        val options = mapOf("sub-file=${srt.absolutePath}" to true, "input-slave=file://${srt.absolutePath}" to false)
        try {
            val plain = radioMedia("$base/clip.mp4")
            val (_, baseDiag, baseline) = try { play(plain, twoSecondsPastAudio(plain)) } finally { plain.release() }
            Log.i(TAG, "dr2 baseline spu=$baseline; $baseDiag")
            for ((opt, appliedFromPlaylist) in options) {
                val trusted = radioMedia("$base/clip.mp4").apply { addOption(":$opt") }
                val (_, ctlDiag, ctl) = try { play(trusted, twoSecondsPastAudio(trusted)) } finally { trusted.release() }
                assertTrue("control: app-added $opt must load the SRT; $ctlDiag baseline=$baseline", ctl > baseline)

                files["/dr2.m3u"] = playlist(opt)
                val (s, diag, spu) = playFirstSubItem(radioMedia("$base/dr2.m3u"))
                Log.i(TAG, "dr2 $opt: fromPlaylist spu=$spu baseline=$baseline control=$ctl")
                assertTrue("entry must play; $diag", (s?.decodedAudio ?: 0) > 0)
                assertEquals("#EXTVLCOPT:$opt applied? $diag baseline=$baseline", appliedFromPlaylist, spu > baseline)
            }
        } finally {
            srt.delete()
        }
    }

    /**
     * dr2: the real wrapper path must not let a playlist's `#EXTVLCOPT:sub-file` open an
     * app file. The probe above shows the inherited sub-item does open it, so this fails
     * if [VLCPlayerWrapper] plays that sub-item (with its playlist options) again.
     * The entry URL is escaped and has a query: the wrapper re-creates it from the
     * sub-item's URI, which must round-trip byte for byte.
     */
    @Test
    fun productionPlayerIgnoresPlaylistSubFile() {
        val srt = File(cache, "dr2-prod.srt").apply { writeText(SRT) }
        val entry = "/clip%20a.mp4?x=1&y=%2F"
        files[entry] = files.getValue("/clip.mp4")
        files["/subfile.m3u"] = "#EXTM3U\n#EXTINF:-1,clip\n#EXTVLCOPT:sub-file=${srt.absolutePath}\n$base$entry\n".toByteArray()
        lateinit var wrapper: VLCPlayerWrapper
        instr.runOnMainSync {
            wrapper = VLCPlayerWrapper(instr.targetContext, 1, CastManager(instr.targetContext))
            wrapper.play(Channel(id = "dr2", name = "dr2", streamURL = "$base/subfile.m3u", group = "test"))
        }
        val states = Collections.synchronizedList(mutableListOf<String>())
        var decodedAudio = 0
        var spu = 0
        try {
            var firstAudioAt = 0L
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                wrapper.playbackState.value.toString().let { if (states.lastOrNull() != it) states += it }
                wrapper.testMediaStats()?.let { decodedAudio = maxOf(decodedAudio, it.decodedAudio) }
                spu = maxOf(spu, wrapper.testSpuTracksCount())
                if (firstAudioAt == 0L && decodedAudio > 0) firstAudioAt = SystemClock.elapsedRealtime()
                if (firstAudioAt > 0 && SystemClock.elapsedRealtime() - firstAudioAt > 2_000) break
                if (wrapper.playbackState.value is PlaybackState.Error) break
                SystemClock.sleep(100)
            }
            val diag = "states=${states.toList()} decodedAudio=$decodedAudio spuTracks=$spu requests=${requests.toList()}"
            Log.i(TAG, diag)
            assertTrue("the entry must be fetched as written; $diag", requests.any { it.startsWith("GET $entry ") })
            assertTrue("the entry must play; $diag", decodedAudio > 0 && "Playing" in states)
            assertEquals("the playlist's sub-file must not be opened; $diag", 0, spu)
        } finally {
            instr.runOnMainSync {
                wrapper.stop()
                wrapper.release()
            }
            srt.delete()
        }
    }

    /** `#EXTM3U` with one entry (the A/V clip), preceded by one `#EXTVLCOPT:` per option. */
    private fun playlist(vararg opts: String): ByteArray =
        ("#EXTM3U\n#EXTINF:-1,clip\n" + opts.joinToString("") { "#EXTVLCOPT:$it\n" } + "$base/clip.mp4\n").toByteArray()

    /** As VLCPlayerWrapper.applyLiveOptions; [noVideo] = false only for the control. */
    private fun radioMedia(url: String, noVideo: Boolean = true) = Media(libVLC, Uri.parse(url)).apply {
        setHWDecoderEnabled(true, false)
        addOption(":network-caching=1000")
        addOption(":live-caching=1000")
        if (noVideo) addOption(":no-video")
    }

    /** Plays [parent] to its end (which fills its sub-items), then plays the first sub-item. */
    private fun playFirstSubItem(parent: Media): Triple<IMedia.Stats?, String, Int> {
        try {
            play(parent) { "EndReached" in it || "EncounteredError" in it }
            val subs = parent.subItems()
            try {
                assertEquals("playlist must yield one sub-item", 1, subs.count)
                val sub = subs.getMediaAt(0)
                try {
                    return play(sub, twoSecondsPastAudio(sub))
                } finally {
                    sub.release()
                }
            } finally {
                subs.release()
            }
        } finally {
            parent.release()
        }
    }

    /** 2 s past [media]'s first decoded audio: ample for 10 fps video to decode and slaves to load. */
    private fun twoSecondsPastAudio(media: IMedia): (List<String>) -> Boolean {
        var firstAudioAt = 0L
        return {
            if (firstAudioAt == 0L && (media.stats?.decodedAudio ?: 0) > 0) firstAudioAt = SystemClock.elapsedRealtime()
            firstAudioAt > 0 && SystemClock.elapsedRealtime() - firstAudioAt > 2_000
        }
    }

    /**
     * Plays [media] on a [VlcFactory] player with an offscreen vout until [done] (or 30 s).
     * Returns the last stats, a diagnostic string, and the most SPU tracks seen (dr2).
     */
    private fun play(media: IMedia, done: (events: List<String>) -> Boolean): Triple<IMedia.Stats?, String, Int> {
        val player = VlcFactory.mediaPlayer(libVLC)
        val events = Collections.synchronizedList(mutableListOf<String>())
        player.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.Playing -> events += "Playing"
                MediaPlayer.Event.EndReached -> events += "EndReached"
                MediaPlayer.Event.EncounteredError -> events += "EncounteredError"
            }
        }
        // A real surface so a vout can open; without one decodedVideo stays 0 even when video decodes.
        val surfaceTexture = SurfaceTexture(false).apply { setDefaultBufferSize(64, 48) }
        instr.runOnMainSync {
            player.vlcVout.setVideoSurface(surfaceTexture)
            player.vlcVout.setWindowSize(64, 48)
            player.vlcVout.attachViews()
        }
        player.media = media
        var stats: IMedia.Stats? = null
        var spu = 0
        try {
            player.play()
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                media.stats?.let { stats = it } // null once the input is gone; keep the last
                spu = maxOf(spu, player.spuTracksCount)
                if (done(events.toList())) break
                SystemClock.sleep(100)
            }
            val s = stats
            val diag = "events=${events.toList()} decodedAudio=${s?.decodedAudio} decodedVideo=${s?.decodedVideo} " +
                "displayedPictures=${s?.displayedPictures} spuTracks=$spu requests=${requests.toList()}"
            Log.i(TAG, diag)
            return Triple(s, diag, spu)
        } finally {
            player.stop()
            instr.runOnMainSync { player.vlcVout.detachViews() }
            surfaceTexture.release()
            player.release()
        }
    }

    /** Minimal HTTP/1.1: GET [files] by path, whole body, no ranges. */
    private fun serve(s: Socket) {
        val r = s.getInputStream().bufferedReader()
        val line = r.readLine() ?: return
        requests += line
        while (!r.readLine().isNullOrEmpty()) Unit
        val body = files[line.split(" ").getOrNull(1)]
        val out = s.getOutputStream()
        val status = if (body == null) "404 Not Found" else "200 OK"
        out.write("HTTP/1.1 $status\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n".toByteArray())
        body?.let(out::write)
        out.flush()
    }

    private companion object {
        const val TAG = "VlcNestedPlaylistTest"
        const val DEADLINE_MS = 30_000L
        const val SRT = "1\n00:00:00,000 --> 00:00:30,000\ndr2\n"
    }
}
