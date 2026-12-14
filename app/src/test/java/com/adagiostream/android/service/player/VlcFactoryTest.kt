package com.adagiostream.android.service.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Audio-only hardening (beads_adagio-ir7.10, port of iOS gnm.4 / 29w): every
 * libVLC instance and player must come from [VlcFactory], which forces
 * `--no-video --no-spu` so the video and subtitle decode paths never run.
 */
class VlcFactoryTest {

    // ---- options ------------------------------------------------------------

    @Test
    fun `options always end with no-video and no-spu, caller options kept in order`() {
        assertTrue(VlcFactory.AUDIO_ONLY.containsAll(listOf("--no-video", "--no-spu")))
        for (extra in listOf(emptyList(), listOf("--aout=aaudio", "--clock-synchro=0"))) {
            val opts = VlcFactory.options(extra)
            assertEquals(extra, opts.take(extra.size))
            assertEquals(listOf("--no-video", "--no-spu"), opts.takeLast(2))
        }
    }

    @Test
    fun `audio-only flags come after a caller's video flags so they win`() {
        assertEquals(listOf("--no-video", "--no-spu"), VlcFactory.options(listOf("--video", "--spu")).takeLast(2))
    }

    // ---- source guard -------------------------------------------------------

    companion object {
        private const val FACTORY_FILE = "VlcFactory.kt"

        // ponytail: regex over comment-stripped source, not a parser; reflection
        // or a JNI bypass still slips through.
        private val forbidden = Regex(
            listOf(
                """\b(LibVLC|MediaPlayer)\s*\(""",      // direct construction
                """::\s*(LibVLC|MediaPlayer)\b""",      // constructor reference
                """typealias\s+\w+\s*=\s*[\w.]*\b(LibVLC|MediaPlayer)\b""",
            ).joinToString("|")
        )

        fun violations(source: String): List<String> {
            val code = source
                .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
                .replace(Regex("""//[^\n]*"""), "")
            return forbidden.findAll(code).map { it.value }.toList()
        }
    }

    @Test
    fun `scanner catches bypass shapes and ignores comments`() {
        val bad = listOf(
            "MediaPlayer(libVLC)", "MediaPlayer (lib)", "MediaPlayer(\n media)",
            "LibVLC(context, opts)", "LibVLC(context)", "org.videolan.libvlc.MediaPlayer(lib)",
            "val f = ::MediaPlayer", "typealias P = org.videolan.libvlc.MediaPlayer",
        )
        for (s in bad) assertTrue(s, violations(s).isNotEmpty())
        val good = listOf(
            "// MediaPlayer(libVLC)", "/* LibVLC(context) */", "var p: MediaPlayer",
            "private var libVLC: LibVLC = VlcFactory.libVLC(context, opts)",
            "VlcFactory.mediaPlayer(libVLC)", "MediaPlayer.Event.Playing",
        )
        for (s in good) assertEquals(s, emptyList<String>(), violations(s))
    }

    @Test
    fun `no LibVLC or MediaPlayer is built outside VlcFactory`() {
        // Unit tests run with the module dir (app/) as the working directory.
        val files = File("src/main").walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java") && it.name != FACTORY_FILE }
            .toList()
        assertTrue("expected to scan app sources, found ${files.size}", files.size > 50)
        val hits = files.flatMap { f ->
            val text = f.readText()
            // Only files that touch libVLC: android.media.MediaPlayer is out of scope.
            if ("org.videolan" !in text) emptyList() else violations(text).map { "${f.name}: $it" }
        }
        assertEquals("bypass VlcFactory: $hits", emptyList<String>(), hits)
    }
}
