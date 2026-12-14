package com.adagiostream.android.service.download

import android.content.Context
import android.os.Environment
import java.io.File
import java.io.IOException

/**
 * Filesystem seam for downloaded track files (baw.6.1).
 *
 * Storage accounting reads [sizeOf] (File.length) as the source of truth — never
 * a DB byte counter. Production writes to app-private
 * `getExternalFilesDir(DIRECTORY_MUSIC)` (no dangerous permission, no Play Store
 * storage-policy review — the ratified baw.6.4 decision).
 *
 * Every `path` is a stored `localPath`: relative to the downloads dir (new rows,
 * built by [DownloadPaths]) or a legacy absolute path. Implementations resolve
 * it and refuse anything outside the downloads dir (beads_adagio-ir7.9).
 */
interface DownloadFileStore {

    /** Absolute, containment-checked path for a stored [path], or null if it escapes the downloads dir. */
    fun resolve(path: String): String?

    /** Current on-disk size of [path] in bytes, or 0 if it does not exist. */
    fun sizeOf(path: String): Long

    fun exists(path: String): Boolean

    /** Appends [len] bytes from [bytes] to [path], creating parent dirs as needed. */
    fun append(path: String, bytes: ByteArray, len: Int)

    /** Truncates [path] to empty (used when a server ignores a Range request). */
    fun truncate(path: String)

    /** Deletes [path]; returns true if a file was removed. */
    fun delete(path: String): Boolean
}

/** A server-supplied path component or stored path would leave the downloads dir (ir7.9). */
class UnsafeDownloadPathException(message: String) : IOException(message)

/**
 * The one set of download filename builders (beads_adagio-ir7.9, iOS gnm.2).
 *
 * Every server-supplied component (track/item id, suffix/ext, inode) must match
 * `[A-Za-z0-9._#-]+` and not be `.`/`..` — otherwise the download fails; it is
 * never sanitized. `#` is allowed for ABS `ep#<show>#<episode>` ids. Names keep
 * the pre-ir7.9 legacy mapping (`[^A-Za-z0-9_-]` → `_` on the id part, ext raw)
 * so existing downloads still resolve.
 */
object DownloadPaths {
    private val ALLOWED = Regex("[A-Za-z0-9._#-]+")
    private val LEGACY_UNSAFE = Regex("[^A-Za-z0-9_-]")

    fun isSafeComponent(c: String?): Boolean = c != null && c != "." && c != ".." && ALLOWED.matches(c)

    private fun safe(c: String?, what: String): String {
        if (!isSafeComponent(c)) throw UnsafeDownloadPathException("unsafe $what: '$c'")
        return c!!
    }

    private fun name(id: String, ext: String?): String =
        id.replace(LEGACY_UNSAFE, "_") + (ext?.takeIf { it.isNotBlank() }?.let { ".${safe(it, "extension")}" } ?: "")

    fun trackFileName(trackId: String, suffix: String?): String = name(safe(trackId, "track id"), suffix)

    /** [recordId] is a book id or `episode:<show>:<episode>` — each `:` part is checked. */
    fun audiobookFileName(recordId: String, ino: String, ext: String?): String =
        name("abs_${safeRecordId(recordId)}_${safe(ino, "inode")}", ext ?: "audio")

    fun audiobookCoverFileName(recordId: String): String = name("abs_${safeRecordId(recordId)}_cover", "webp")

    private fun safeRecordId(recordId: String): String =
        recordId.also { id -> id.split(':').forEach { safe(it, "item id") } }
}

/**
 * Production [DownloadFileStore] backed by app-private external storage.
 */
class AppFileDownloadStore(private val downloadsDir: () -> File) : DownloadFileStore {

    constructor(context: Context) : this({
        File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, "downloads")
    })

    /**
     * The single resolver + containment check for every op. Relative paths
     * resolve against the downloads dir; absolute ones under it are used as-is;
     * legacy absolute ones from an older base (external↔internal fallback,
     * storage move) are rebased by filename — downloads are flat. Whatever the
     * route, the canonical result must sit inside the downloads dir or this throws.
     */
    private fun fileOf(path: String): File {
        val base = downloadsDir().apply { if (!exists()) mkdirs() }.canonicalFile
        val stored = File(path)
        val inside = { f: File -> f.canonicalPath.startsWith(base.path + File.separator) }
        val candidate = when {
            !stored.isAbsolute -> File(base, path)
            inside(stored) -> stored
            stored.parentFile?.name == "downloads" -> File(base, stored.name)
            else -> throw UnsafeDownloadPathException("path outside downloads: $path")
        }
        if (!inside(candidate)) throw UnsafeDownloadPathException("path escapes downloads: $path")
        return candidate.canonicalFile
    }

    private fun fileOrNull(path: String): File? = try { fileOf(path) } catch (_: IOException) { null }

    override fun resolve(path: String): String? = fileOrNull(path)?.path

    override fun sizeOf(path: String): Long = fileOrNull(path)?.takeIf { it.exists() }?.length() ?: 0L

    override fun exists(path: String): Boolean = fileOrNull(path)?.exists() == true

    override fun append(path: String, bytes: ByteArray, len: Int) {
        val f = fileOf(path)
        f.parentFile?.let { if (!it.exists()) it.mkdirs() }
        java.io.FileOutputStream(f, /* append = */ true).use { it.write(bytes, 0, len) }
    }

    override fun truncate(path: String) {
        val f = fileOf(path)
        if (f.exists()) java.io.FileOutputStream(f, /* append = */ false).use { /* opens at 0 */ }
    }

    // Refuses (false) rather than throws: callers delete the row next, and a
    // poisoned path must not make the row undeletable.
    override fun delete(path: String): Boolean = fileOrNull(path)?.let { it.exists() && it.delete() } == true
}
