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
 * Every `path` is a stored `localPath`: absolute (new rows — see
 * [DownloadFileStore.resolve]), relative to a downloads dir, or a legacy
 * absolute path from an older base. Implementations resolve
 * it and refuse anything outside the downloads dir (beads_adagio-ir7.9).
 */
interface DownloadFileStore {

    /**
     * Absolute, containment-checked path for a stored [path], or null if it escapes the downloads dirs.
     *
     * Writers store this resolved ABSOLUTE path, not the relative name (PO, 2026-12-14 —
     * deliberately unlike iOS): a build rolled back to before ir7.9 only understands
     * absolute rows, and an absolute row pins which root (external vs the internal
     * fallback) the file was written to.
     */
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

    /**
     * [recordId] is a book id or `episode:<show>:<episode>` — each `:` part is checked.
     * An unsafe/missing [ext] (`mp3?a`, `%33`…) falls back to `audio` rather than failing the book.
     *
     * [accountId] is in the name (beads_adagio-aqd3): each account has its own copy, so two accounts' downloads of
     * one item never share a file. Downloads from before it keep their old names, which their rows record.
     * ponytail: `abs_<account>_<record>_…` is unambiguous for UUID account ids (no `_`); add a separator if ids change.
     */
    fun audiobookFileName(accountId: String, recordId: String, ino: String, ext: String?): String =
        name("abs_${safe(accountId, "account id")}_${safeRecordId(recordId)}_${safe(ino, "inode")}", ext?.takeIf(::isSafeComponent) ?: "audio")

    fun audiobookCoverFileName(accountId: String, recordId: String): String =
        name("abs_${safe(accountId, "account id")}_${safeRecordId(recordId)}_cover", "webp")

    /**
     * The names every download had before aqd3, without the account (beads_adagio-grgw). Never written now: only to
     * find a partial left by a download that was running at the update.
     */
    fun oldAudiobookFileName(recordId: String, ino: String, ext: String?): String =
        name("abs_${safeRecordId(recordId)}_${safe(ino, "inode")}", ext?.takeIf(::isSafeComponent) ?: "audio")

    fun oldAudiobookCoverFileName(recordId: String): String = name("abs_${safeRecordId(recordId)}_cover", "webp")

    /** True for a name [audiobookCoverFileName] gives. */
    fun isAudiobookCoverFileName(name: String?): Boolean = name != null && AUDIOBOOK_COVER.matches(name)

    private val AUDIOBOOK_COVER = Regex("abs_[A-Za-z0-9_-]+_cover\\.webp")

    fun isSafeRecordId(recordId: String): Boolean = recordId.split(':').all(::isSafeComponent)

    private fun safeRecordId(recordId: String): String =
        recordId.also { id -> id.split(':').forEach { safe(it, "item id") } }
}

/** Where downloads are kept: external `Music/downloads` first, then `filesDir/downloads`. */
fun downloadRoots(context: Context): List<File> = listOfNotNull(
    context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let { File(it, "downloads") },
    File(context.filesDir, "downloads"),
)

/**
 * Production [DownloadFileStore] backed by app-private storage.
 *
 * Two roots: external `Music/downloads` (primary) and `filesDir/downloads`
 * (where writes land while external storage is unavailable). A row may point
 * at either, so containment means "inside either root".
 */
class AppFileDownloadStore(private val roots: () -> List<File>) : DownloadFileStore {

    constructor(context: Context) : this({ downloadRoots(context) })

    /**
     * The single resolver + containment check for every op. Absolute paths
     * inside a root are used as-is; relative ones, and legacy absolute ones
     * from a base that is no longer a root (storage move), are looked up by
     * name in each root — downloads are flat — preferring the root where the
     * file exists, else the primary. Whatever the route, the canonical result
     * must sit inside a root or this throws.
     */
    private fun fileOf(path: String): File {
        val bases = roots().map { it.canonicalFile }
        bases.first().let { if (!it.exists()) it.mkdirs() }
        val stored = File(path)
        val inside = { f: File -> f.canonicalPath.let { p -> bases.any { p.startsWith(it.path + File.separator) } } }
        val inRoots = { rel: String -> bases.map { File(it, rel) }.let { c -> c.firstOrNull { it.exists() } ?: c.first() } }
        val candidate = when {
            !stored.isAbsolute -> inRoots(path)
            inside(stored) -> stored
            stored.parentFile?.name == "downloads" -> inRoots(stored.name)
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
