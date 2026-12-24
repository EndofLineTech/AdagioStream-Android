package com.adagiostream.android.util

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.adagiostream.android.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Persistent file-based logger for debugging player, CarPlay/Android Auto,
 * and SXM metadata issues. Logs are written to the app's files directory
 * and can be exported via share.
 *
 * Mirrors the iOS DebugLogger implementation.
 */
object DebugLogger {
    private const val TAG = "DebugLogger"
    private const val LOG_FILE = "adagiostream-debug.log"
    private const val PREV_LOG_FILE = "adagiostream-debug-prev.log"
    private const val SHARE_LOG_FILE = "adagiostream-debug-share.log"
    private const val MAX_FILE_SIZE = 2L * 1024 * 1024 // 2 MB

    @Volatile
    var isEnabled: Boolean = false

    private var logDir: File? = null
    /** Never shut down (see [logCrash]); a test swaps it. */
    @VisibleForTesting
    internal var executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        logDir = context.filesDir
        // Left by a rewrite cut short (cleanFiles): log text, never kept.
        for (name in LOG_FILES) File(context.filesDir, "$name$CLEANING").delete()
    }

    private val LOG_FILES = listOf(LOG_FILE, PREV_LOG_FILE)

    /** The suffix of a log file's cleaned copy while [cleanFiles] writes it. Not backed up, like the logs. */
    private const val CLEANING = ".tmp"

    fun log(
        message: String,
        category: Category = Category.GENERAL,
        tag: String? = null,
    ) {
        if (!isEnabled) return
        val timestamp = dateFormat.format(Date())
        val caller = tag ?: inferCaller()
        val redacted = UrlSanitizer.redactLog(message)
        val entry = "[$timestamp] [${category.label}] [$caller] $redacted\n"

        // Also emit to logcat for real-time viewing
        Log.d("Adagio/${category.label}", redacted)

        write {
            try {
                val dir = logDir ?: return@write
                val logFile = File(dir, LOG_FILE)
                rotateIfNeeded(dir, logFile)

                if (!logFile.exists()) {
                    val header = "=== AdagioStream Debug Log === v${BuildConfig.VERSION_NAME}\n\n"
                    logFile.writeText(header)
                }
                logFile.appendText(entry)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write log: ${e.javaClass.simpleName}")
            }
        }
    }

    fun logCrash(thread: Thread, throwable: Throwable) {
        // Flush pending async writes so context leading up to the crash is preserved. Never shut down: other
        // threads may still log, and execute() on a shut-down executor throws into them.
        try {
            executor.submit {}.get(500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }

        val timestamp = dateFormat.format(Date())
        val stack = crashStack(throwable)
        val entry = "[$timestamp] [CRASH] [thread=${UrlSanitizer.redactLog(thread.name)}]\n$stack\n"

        Log.e("Adagio/CRASH", stack)

        try {
            val dir = logDir ?: return
            val logFile = File(dir, LOG_FILE)
            if (!logFile.exists()) {
                val header = "=== AdagioStream Debug Log === v${BuildConfig.VERSION_NAME}\n\n"
                logFile.writeText(header)
            }
            logFile.appendText(entry)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write crash log: ${e.javaClass.simpleName}")
        }
    }

    /** Logs a crash, then hands it on cleaned. Once per process: an app created again (tests) doesn't wrap it twice. */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(previous))
    }

    /** Whatever fails here, [previous] is still called, or the process may hang instead of dying. */
    private class CrashHandler(val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            try {
                logCrash(thread, throwable)
            } catch (_: Throwable) {
            }
            val safe = try {
                withoutLogins(throwable)
            } catch (_: Throwable) {
                Throwable("(hidden)").also { runCatching { it.stackTrace = throwable.stackTrace } } // no text could be read safely
            }
            previous?.uncaughtException(thread, safe)
        }
    }

    /** Redacted stack trace; feeds both the crash logcat line and the log file. */
    internal fun crashStack(throwable: Throwable): String =
        UrlSanitizer.redactLog(StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString())

    /**
     * [t] for a log line that isn't a crash: each class and frame, of its causes and suppressed ones too, and no
     * message, which can quote an address, a login or a name (5x0g).
     */
    internal fun stackForLog(t: Throwable): String = buildString {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        fun add(x: Throwable, label: String, indent: String) {
            if (seen.size >= MAX_THROWABLES || !seen.add(x)) return
            append(indent).append(label).append(x.javaClass.name).append('\n')
            for (frame in x.stackTrace) append(indent).append("\tat ").append(frame).append('\n')
            for (s in x.suppressed) add(s, "Suppressed: ", "$indent\t")
            x.cause?.let { add(it, "Caused by: ", indent) }
        }
        add(t, "", "")
    }.trimEnd()

    /**
     * [t] for the system's crash handler, whose report (Play Console, bug reports) holds every message as it is.
     * The same one unless a login is in it.
     */
    internal fun withoutLogins(t: Throwable): Throwable {
        val stack = t.stackTraceToString()
        return if (UrlSanitizer.redactLog(stack) == stack) t else RedactedCrash(t, Collections.newSetFromMap(IdentityHashMap()))
    }

    /** At most this many throwables in a cleaned crash: a cycle or a wide tree must not hang the crashing thread. */
    private const val MAX_THROWABLES = 50

    /**
     * A throwable's text cleaned on the crashing thread: at most this long, so [MAX_THROWABLES] of them stay quick. A
     * longer one is cut, and its last line group hidden.
     */
    private const val MAX_CRASH_TEXT = 4_096

    private fun crashText(t: Throwable): String = t.toString().let {
        if (it.length > MAX_CRASH_TEXT) UrlSanitizer.redactLog(it.take(MAX_CRASH_TEXT), cutOff = true) else UrlSanitizer.redactLog(it)
    }

    /** [seen]: every throwable copied so far, so each is copied once, and a budget. */
    private class RedactedCrash(t: Throwable, seen: MutableSet<Throwable>) : Throwable(crashText(t)) {
        init {
            seen += t
            stackTrace = t.stackTrace
            fun next(it: Throwable) = seen.size < MAX_THROWABLES && it !in seen
            t.cause?.takeIf(::next)?.let { initCause(RedactedCrash(it, seen)) }
            t.suppressed.forEach { if (next(it)) addSuppressed(RedactedCrash(it, seen)) }
        }

        /** The original toString(), cleaned: the class name first, or only "(hidden)" if it held a run too long to clean. */
        override fun toString(): String = message.orEmpty()
    }

    fun logFileSize(): String {
        val dir = logDir ?: return "0 KB"
        val file = File(dir, LOG_FILE)
        if (!file.exists()) return "0 KB"
        val size = file.length()
        return when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "${size / 1024} KB"
            else -> String.format(Locale.US, "%.1f MB", size.toDouble() / (1024 * 1024))
        }
    }

    fun logFile(): File? {
        val dir = logDir ?: return null
        val file = File(dir, LOG_FILE)
        return if (file.exists()) file else null
    }

    /**
     * Redacted copy of the log for sharing, so lines written before a redactor fix never leave the device raw.
     * Does file IO (≤2 MB); call off the main thread.
     */
    fun shareableLogFile(): File? = afterWrites {
        val source = logFile() ?: return@afterWrites null
        try {
            // Line by line: the cleaner cuts long text, and a line it can't clean hides only itself.
            // ponytail: a login an older build split over two raw lines isn't joined here; a saved one is hidden by value.
            File(source.parentFile, SHARE_LOG_FILE).apply {
                bufferedWriter().use { out -> source.forEachLine { out.write(UrlSanitizer.redactLog(it)); out.write("\n") } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare shareable log: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Cleans the log files again with [clean], after the writes queued before: for secrets the cleaner is about to
     * forget, which older lines can still hold (i950). A file that can't be cleaned is deleted.
     */
    fun cleanFiles(clean: (String) -> String) = write {
        val dir = logDir ?: return@write
        for (name in LOG_FILES) {
            val file = File(dir, name)
            if (!file.exists()) continue
            val cleaned = File(dir, "$name$CLEANING")
            try {
                cleaned.bufferedWriter().use { out -> file.forEachLine { out.write(clean(it)); out.write("\n") } }
                if (!cleaned.renameTo(file)) throw java.io.IOException("not renamed")
            } catch (e: Exception) {
                cleaned.delete()
                file.delete()
                Log.w(TAG, "Log file deleted: it could not be cleaned (${e.javaClass.simpleName})")
            }
        }
    }

    /** [block] after the writes queued before it, so it reads a file they have cleaned; here if the writer is stopped. */
    private fun afterWrites(block: () -> File?): File? = try {
        executor.submit(java.util.concurrent.Callable(block)).get()
    } catch (_: RejectedExecutionException) {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "Failed to prepare shareable log: ${e.javaClass.simpleName}")
        null
    }

    fun clearLogs() {
        write {
            val dir = logDir ?: return@write
            File(dir, LOG_FILE).delete()
            File(dir, PREV_LOG_FILE).delete()
            File(dir, SHARE_LOG_FILE).delete()
            for (name in LOG_FILES) File(dir, "$name$CLEANING").delete()
        }
    }

    /** A logger must never crash the app: a refused write is only said, in the system log. */
    private fun write(block: () -> Unit) {
        try {
            executor.execute(block)
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "Log file not written: the writer is stopped")
        }
    }

    private fun rotateIfNeeded(dir: File, logFile: File) {
        if (!logFile.exists() || logFile.length() <= MAX_FILE_SIZE) return
        val prevFile = File(dir, PREV_LOG_FILE)
        prevFile.delete()
        logFile.renameTo(prevFile)
    }

    private fun inferCaller(): String {
        val stack = Throwable().stackTrace
        // Skip DebugLogger frames
        val frame = stack.firstOrNull { !it.className.contains("DebugLogger") }
            ?: return "?"
        val className = frame.className.substringAfterLast('.')
        return "$className:${frame.lineNumber}"
    }

    enum class Category(val label: String) {
        GENERAL("GENERAL"),
        PLAYER("PLAYER"),
        AUDIO("AUDIO"),
        AUTO("AUTO"),
        VLC("VLC"),
        INTERRUPT("INTERRUPT"),
        NOWPLAY("NOWPLAY"),
        TIMESHIFT("TIMESHIFT"),
        SXM("SXM"),
        ESPN("ESPN"),
        IMGCACHE("IMGCACHE"),
        DOWNLOAD("DOWNLOAD"),
    }
}
