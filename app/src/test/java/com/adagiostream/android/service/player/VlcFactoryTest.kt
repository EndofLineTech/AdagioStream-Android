package com.adagiostream.android.service.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Audio-only hardening (beads_adagio-ir7.10, port of iOS gnm.4 / 29w): every
 * libVLC instance and player must come from [VlcFactory], which forces
 * `--no-video --no-spu --no-sub-autodetect-file` so video and subtitle decoders are never created.
 */
class VlcFactoryTest {

    // ---- options ------------------------------------------------------------

    @Test
    fun `options always end with the audio-only flags, caller options kept in order`() {
        for (extra in listOf(emptyList(), listOf("--clock-synchro=0", "--no-audio-time-stretch"))) {
            val opts = VlcFactory.options(extra)
            assertEquals(extra, opts.take(extra.size))
            assertEquals(FORCED, opts.takeLast(FORCED.size))
        }
    }

    @Test
    fun `audio-only flags come after a caller's video flags so they win`() {
        val opts = VlcFactory.options(listOf("--video", "--spu", "--sub-autodetect-file"))
        assertEquals(FORCED, opts.takeLast(FORCED.size))
    }

    @Test
    fun `libVLC writes nothing to Android's log, since its errors name the stream address (hgd)`() {
        assertEquals("--verbose=-1", VlcFactory.options(listOf("--verbose=2")).last { it.startsWith("--verbose") })
    }

    // ---- source guard -------------------------------------------------------

    companion object {
        private val FORCED = listOf("--no-video", "--no-spu", "--no-sub-autodetect-file", "--verbose=-1")
        private const val FACTORY_PATH = "src/main/java/com/adagiostream/android/service/player/VlcFactory.kt"

        // ponytail: regex over literal-, comment- and backtick-stripped source, not a parser.
        // Known gaps: a raw string ending in 4+ quotes, nested block comments,
        // '"' inside a "${...}" template, and reflection/JNI can still slip through.
        private val forbidden = Regex(
            listOf(
                """\b(LibVLC|MediaPlayer)\s*\(""",      // direct construction
                """::\s*(LibVLC|MediaPlayer)\b""",      // constructor reference
                """typealias\s+\w+\s*=\s*[\w.]*\b(LibVLC|MediaPlayer)\b""",
                """import\s+org\.videolan\.libvlc\.(LibVLC|MediaPlayer)\s+as\b""", // alias hides the name
                """\b(LibVLCFactory|getFromOptions|getFromContext)\b""", // AAR factory: flagless LibVLC
            ).joinToString("|")
        )

        // One left-to-right pass, so whichever starts first wins: a "/*" inside a
        // string is not a comment, and a quote inside a comment is not a string.
        private val literalOrComment = Regex(
            listOf(
                "\"\"\"[\\s\\S]*?\"\"\"",                  // raw string
                """"(?:\\.|[^"\\\n])*"""",                 // string
                """'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'""", // char
                """//[^\n]*""",
                """/\*[\s\S]*?\*/""",
            ).joinToString("|")
        )

        fun violations(source: String): List<String> {
            val code = literalOrComment.replace(source, " ").replace("`", "")
            return forbidden.findAll(code).map { it.value }.toList()
        }
    }

    @Test
    fun `scanner catches bypass shapes and ignores comments`() {
        val bad = listOf(
            "MediaPlayer(libVLC)", "MediaPlayer (lib)", "MediaPlayer(\n media)",
            "LibVLC(context, opts)", "LibVLC(context)", "org.videolan.libvlc.MediaPlayer(lib)",
            "val f = ::MediaPlayer", "typealias P = org.videolan.libvlc.MediaPlayer",
            // import alias, then construct through the alias
            "import org.videolan.libvlc.MediaPlayer as VP\nval p = VP(lib)",
            "import org.videolan.libvlc.LibVLC as L",
            // public AAR factory builds a flagless LibVLC
            "LibVLCFactory().getFromOptions(ctx, opts)", "factory.getFromContext(ctx)",
            "val f = LibVLCFactory()",
            // string literals must not hide real code from the scanner
            "val mime = \"audio/*\"\nval p = MediaPlayer(lib)\n/* trailing */",
            "val u = \"http://x\"; val p = MediaPlayer(lib)",
            "val r = \"\"\"a/*b\"\"\"; LibVLC(ctx)",
            // backticked identifiers name the same class
            "val p = `MediaPlayer`(lib)", "`LibVLC`(ctx, opts)", "val f = ::`MediaPlayer`",
            "import org.videolan.libvlc.`MediaPlayer` as VP",
        )
        assertEquals("missed bypasses", emptyList<String>(), bad.filter { violations(it).isEmpty() })
        val good = listOf(
            "// MediaPlayer(libVLC)", "/* LibVLC(context) */", "var p: MediaPlayer",
            "private var libVLC: LibVLC = VlcFactory.libVLC(context, opts)",
            "VlcFactory.mediaPlayer(libVLC)", "MediaPlayer.Event.Playing",
            "val s = \"MediaPlayer(x) LibVLCFactory\"", "// it's \"LibVLC(\" in prose",
            "val c = '\"'; val d = VlcFactory.mediaPlayer(lib)",
            "import org.videolan.libvlc.MediaPlayer",
        )
        for (s in good) assertEquals(s, emptyList<String>(), violations(s))
    }

    @Test
    fun `no LibVLC or MediaPlayer is built outside VlcFactory`() {
        // Unit tests run with the module dir (app/) as the working directory.
        // Every source set except tests (main, debug, release, flavors...).
        val files = File("src").listFiles { d -> d.isDirectory && d.name !in setOf("test", "androidTest") }!!
            .flatMap { it.walkTopDown() }
            .filter { it.isFile && it.extension in setOf("kt", "java") && it.invariantSeparatorsPath != FACTORY_PATH }
        assertTrue("expected to scan app sources, found ${files.size}", files.size > 50)
        val hits = files.flatMap { f ->
            val text = f.readText()
            // Only files that touch libVLC: android.media.MediaPlayer is out of scope.
            if ("org.videolan" !in text) emptyList() else violations(text).map { "${f.path}: $it" }
        }
        assertEquals("bypass VlcFactory: $hits", emptyList<String>(), hits)
    }
}
