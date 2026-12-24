package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DebugLoggerTest {

    @Test
    fun `shareableLogFile is a redacted copy and leaves the source untouched`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        // Raw lines as an older build (pre-redactor-fix) could have written them.
        val raw = "open http://h:8080/alice/SECRET/123.\n" +
            "cam rtsp://bob:p@ss@cam.example/s\n" +
            "hdr Authorization: Bearer tok999\n"
        val source = File(context.filesDir, "adagiostream-debug.log").apply { writeText(raw) }

        val shared = DebugLogger.shareableLogFile()

        assertNotNull(shared)
        assertEquals("adagiostream-debug-share.log", shared!!.name)
        val text = shared.readText()
        for (secret in listOf("alice", "SECRET", "bob", "p@ss", "tok999")) {
            assertFalse("leaked '$secret' in: $text", text.contains(secret))
        }
        assertTrue(text.contains("h:8080/****/****/123."))
        assertEquals(raw, source.readText())
    }

    @Test
    fun `a long shared log is cleaned line by line, so only a line that can't be cleaned is hidden (w002)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val log = "line http://h/a.mp3 ok\n".repeat(100_000) + "x".repeat(10_000) + "\nlast /live/alice/s3cret/1.ts\n"
        File(context.filesDir, "adagiostream-debug.log").writeText(log)

        val text = DebugLogger.shareableLogFile()!!.readText()

        assertEquals("line http://h/a.mp3 ok\n".repeat(100_000) + "(hidden)\nlast /live/****/****/1.ts\n", text)
    }

    @Test
    fun `a crash is handed on without the login in its messages (hgd)`() {
        val cause = IllegalStateException("http://h/live/alice/s3cret/1.ts")
        val crash = RuntimeException("load http://h/x?token=tok999", cause)

        val safe = DebugLogger.withoutLogins(crash)

        val text = java.io.StringWriter().also { safe.printStackTrace(java.io.PrintWriter(it)) }.toString()
        for (secret in listOf("alice", "s3cret", "tok999")) assertFalse(text, text.contains(secret))
        assertTrue(text, text.contains("java.lang.IllegalStateException: http://h/live/****/****/1.ts"))
        assertEquals(crash.stackTrace.toList(), safe.stackTrace.toList())
        assertEquals(cause.stackTrace.toList(), safe.cause!!.stackTrace.toList())

        val harmless = RuntimeException("boom")
        assertTrue(DebugLogger.withoutLogins(harmless) === harmless)
    }

    @Test
    fun `suppressed exceptions are handed on too, cleaned (ywu3)`() {
        val crash = RuntimeException("load http://h/x?token=tok999")
        crash.addSuppressed(IllegalStateException("submitted from http://h/live/alice/s3cret/1.ts"))

        val safe = DebugLogger.withoutLogins(crash)

        assertEquals(1, safe.suppressed.size)
        assertEquals("java.lang.IllegalStateException: submitted from http://h/live/****/****/1.ts", safe.suppressed[0].toString())
        assertEquals(crash.suppressed[0].stackTrace.toList(), safe.suppressed[0].stackTrace.toList())
    }

    @Test
    fun `logging goes on after a crash was logged (ywu3)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val file = File(context.filesDir, "adagiostream-debug.log").apply { delete() }
        DebugLogger.isEnabled = true
        try {
            DebugLogger.logCrash(Thread.currentThread(), RuntimeException("boom"))
            DebugLogger.log("after the crash")
            val until = System.currentTimeMillis() + 5_000
            while (!file.readText().contains("after the crash") && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(file.readText(), file.readText().contains("after the crash"))
        } finally {
            DebugLogger.isEnabled = false
        }
    }

    /**
     * beads_adagio-p1bk: no log line names a channel today (ids only), but every line goes through redactLog, so a
     * channel name an older build gave a shared stream, its address with the login, is logged without the login.
     */
    @Test
    fun `a channel name holding a stream's login is logged without it (p1bk)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val file = File(context.filesDir, "adagiostream-debug.log").apply { delete() }
        DebugLogger.isEnabled = true
        try {
            val names = listOf(
                "http://dave:pw7secret@tv.example/live/1.ts", "dave:pw7secret@tv.example",
                "http://tv.example/get.php?username=dave&password=pw7secret",
            )
            names.forEach { DebugLogger.log("channel name=$it") }
            DebugLogger.log("done")
            val until = System.currentTimeMillis() + 5_000
            while (!(file.exists() && file.readText().contains("done")) && System.currentTimeMillis() < until) Thread.sleep(20)
            val text = file.readText()
            assertEquals(text, 3, Regex("channel name=").findAll(text).count())
            for (secret in listOf("dave", "pw7secret")) assertFalse(text, text.contains(secret))
        } finally {
            DebugLogger.isEnabled = false
        }
    }

    @Test
    fun `the previous crash handler is called even when the crash can't be cleaned or logged, and is wrapped once (ywu3)`() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val handedOn = mutableListOf<Throwable>()
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, t -> handedOn += t }
            DebugLogger.installCrashHandler()
            DebugLogger.installCrashHandler() // the app is created again, as in every Robolectric test

            val broken = object : RuntimeException("http://h/live/alice/s3cret/1.ts") {
                override fun toString(): String = throw IllegalStateException("no text")
            }
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), broken)

            assertEquals(1, handedOn.size)
            val text = handedOn[0].message.orEmpty()
            assertFalse(text, text.contains("alice") || text.contains("s3cret"))
            assertEquals(broken.stackTrace.toList(), handedOn[0].stackTrace.toList())

            // Even its stack trace can't be read: still handed on.
            val worse = object : RuntimeException("x") {
                override fun toString(): String = throw IllegalStateException("no text")
                override fun getStackTrace(): Array<StackTraceElement> = throw IllegalStateException("no stack")
            }
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), worse)
            assertEquals(2, handedOn.size)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test(timeout = 10_000)
    fun `a crash with a cause cycle or many suppressed exceptions is cleaned quickly and once each (PR 112)`() {
        val a = RuntimeException("http://h/live/alice/s3cret/1.ts")
        val b = IllegalStateException("b")
        a.initCause(b)
        b.initCause(a)
        val safeA = DebugLogger.withoutLogins(a)
        assertEquals("java.lang.IllegalStateException: b", safeA.cause.toString())
        assertEquals(null, safeA.cause!!.cause)

        // Each level holds the next one ten times: 10^10 nodes if every one is followed.
        var level: Throwable = IllegalStateException("bottom")
        repeat(10) { val up = IllegalStateException("level $it"); repeat(10) { up.addSuppressed(level) }; level = up }
        val top = RuntimeException("token=tok999").apply { addSuppressed(level) }
        assertEquals("java.lang.RuntimeException: token=****", DebugLogger.withoutLogins(top).toString())

        // Many distinct ones: kept within a budget.
        val wide = RuntimeException("token=tok999").apply { repeat(500) { addSuppressed(IllegalStateException("s$it")) } }
        assertTrue(DebugLogger.withoutLogins(wide).suppressed.size <= 50)
    }

    @Test
    fun `a stack for the log has classes and frames but no message, also of causes and suppressed ones (5x0g)`() {
        val cause = IllegalStateException("http://h/live/alice/s3cret/1.ts")
        val t = RuntimeException("open My Channel", cause).apply { addSuppressed(Throwable("submitted for Bob's list")) }

        val text = DebugLogger.stackForLog(t)

        for (secret in listOf("alice", "s3cret", "My Channel", "Bob")) assertFalse(text, text.contains(secret))
        assertTrue(text, text.startsWith("java.lang.RuntimeException\n\tat "))
        assertTrue(text, text.contains("Caused by: java.lang.IllegalStateException\n"))
        assertTrue(text, text.contains("Suppressed: java.lang.Throwable\n"))
        assertTrue(text, text.contains("DebugLoggerTest"))
        val loop = RuntimeException("a").also { val b = IllegalStateException("b", it); it.initCause(b) }
        assertTrue(DebugLogger.stackForLog(loop).lines().size < 1_000) // a cause cycle ends
    }

    @Test
    fun `a crash log keeps classes and frames but no exception message (airg)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val log = File(context.filesDir, "adagiostream-debug.log").apply { delete() }
        val crash = IllegalStateException(
            "open Alice Smith's list",
            java.io.IOException("Failed https://tv.example.com/live/42.ts for Alice Smith"),
        ).apply { addSuppressed(RuntimeException("Bob Jones at https://other.example/x")) }

        DebugLogger.logCrash(Thread.currentThread(), crash)

        val text = log.readText()
        for (leak in listOf("Alice", "Smith", "Bob", "Jones", "tv.example.com", "other.example", "42.ts", "Failed")) {
            assertFalse(text, text.contains(leak))
        }
        assertTrue(text, text.contains("[CRASH]"))
        assertTrue(text, text.contains("java.lang.IllegalStateException\n\tat "))
        assertTrue(text, text.contains("Caused by: java.io.IOException\n"))
        assertTrue(text, text.contains("Suppressed: java.lang.RuntimeException\n"))
        assertTrue(text, text.contains("DebugLoggerTest"))
        val logcat = ShadowLog.getLogsForTag("Adagio/CRASH").joinToString { it.msg }
        assertFalse(logcat, logcat.contains("Alice") || logcat.contains("tv.example.com"))
    }

    @Test
    fun `logging and clearing never throw into the caller, and say the file was not written (5x0g)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val writer = DebugLogger.executor
        DebugLogger.isEnabled = true
        try {
            DebugLogger.executor = java.util.concurrent.Executors.newSingleThreadExecutor().apply { shutdown() }
            ShadowLog.clear()
            DebugLogger.log("first")
            DebugLogger.log("second")
            DebugLogger.clearLogs()
            val said = ShadowLog.getLogsForTag("DebugLogger").map { it.msg }
            assertEquals(said.toString(), 3, said.count { it.contains("not written") })
            assertTrue(ShadowLog.getLogsForTag("Adagio/GENERAL").any { it.msg == "second" })
        } finally {
            DebugLogger.executor = writer
            DebugLogger.isEnabled = false
        }
    }

    @org.junit.After
    fun forgetSecrets() = UrlSanitizer.rememberSecrets(emptyList())

    @Test
    fun `the log files are cleaned of secrets about to be forgotten, before a share reads them (i950)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val log = File(context.filesDir, "adagiostream-debug.log").apply { writeText("[t] test gone1234 ok\n[t] /live/alice/s3cret/1.ts\n") }
        val prev = File(context.filesDir, "adagiostream-debug-prev.log").apply { writeText("[t] older gone1234\n") }

        DebugLogger.cleanFiles(UrlSanitizer.logCleaner(listOf("gone1234")))
        val shared = DebugLogger.shareableLogFile()!!.readText()

        assertEquals("[t] test **** ok\n[t] /live/****/****/1.ts\n", shared)
        assertEquals("[t] test **** ok\n[t] /live/alice/s3cret/1.ts\n", log.readText())
        assertEquals("[t] older ****\n", prev.readText())
        prev.delete()
    }

    @Test
    fun `a crash's thread name and long messages are cleaned, the messages within a budget (i950)`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        val log = File(context.filesDir, "adagiostream-debug.log").apply { delete() }
        UrlSanitizer.rememberSecrets(listOf("thrd5ecret"))
        DebugLogger.logCrash(Thread("load thrd5ecret ?token=tok999"), RuntimeException("x"))
        val text = log.readText()
        assertFalse(text, text.contains("thrd5ecret") || text.contains("tok999"))

        val long = RuntimeException("token=tok999 " + "word ".repeat(3_000))
        val safe = DebugLogger.withoutLogins(long)
        assertFalse(safe.toString().contains("tok999"))
        assertTrue(safe.toString().length < 10_000)
    }

    private val cleaningCopies = listOf("adagiostream-debug.log.tmp", "adagiostream-debug-prev.log.tmp")

    @Test
    fun `a log file's copy left by a cut-short clean is deleted at start and by clearing the logs (PR 149)`() {
        val context = RuntimeEnvironment.getApplication()
        val copies = cleaningCopies.map { File(context.filesDir, it) }
        copies.forEach { it.writeText("[t] gone1234") }
        DebugLogger.init(context)
        copies.forEach { assertFalse(it.name, it.exists()) }

        copies.forEach { it.writeText("[t] gone1234") }
        DebugLogger.clearLogs() // also what Delete All My Data calls
        DebugLogger.shareableLogFile() // after the queued writes
        copies.forEach { assertFalse(it.name, it.exists()) }
    }

    @Test
    fun `every file with log text or unsent book places is kept out of backup and device transfer (PR 149, airg, 4vqt)`() {
        val logs = listOf("adagiostream-debug.log", "adagiostream-debug-prev.log", "adagiostream-debug-share.log")
        // The queue's key and set-aside copies are in noBackupFilesDir, which neither backup nor transfer takes.
        val queue = listOf("abs_progress_queue.json", "abs_progress_queue.json.meanwhile", "abs_progress_queue.json.tmp")
        val backup = File("src/main/res/xml/backup_rules.xml").readText()
        val extraction = File("src/main/res/xml/data_extraction_rules.xml").readText()
        val cloud = extraction.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
        val transfer = extraction.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        for (name in logs + cleaningCopies + queue) {
            for ((what, rules) in listOf("backup" to backup, "cloud" to cloud, "transfer" to transfer)) {
                assertTrue("$name in $what", rules.contains("<exclude domain=\"file\" path=\"$name\" />"))
            }
        }
        for ((what, rules) in listOf("backup" to backup, "cloud" to cloud, "transfer" to transfer)) {
            val excludes = Regex("path=\"([^\"]+)\"").findAll(rules).map { it.groupValues[1] }.toList()
            assertEquals("each once in $what", excludes.distinct(), excludes)
        }
    }
}
