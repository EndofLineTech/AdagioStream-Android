package com.adagiostream.android.service.persistence

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Files that are replaced in one step, and never lost because they could not be read (beads_adagio-8c9). The
 * caller doesn't write over a file that can't be read for the moment, and sees to it that nothing else uses the
 * same file meanwhile. Temporary files and copies go to [asideDir], which must not be backed up: they can hold
 * logins. "Delete All My Data" clears them there.
 */
class SafeFiles(private val asideDir: () -> File) {
    /** Files whose content could not be read: a copy is kept before one is replaced or deleted. */
    private val unread: MutableSet<File> = ConcurrentHashMap.newKeySet()

    fun <T> tracked(file: File, read: () -> T): T = try {
        read().also { unread -= file }
    } catch (e: Exception) {
        unread += file
        throw e
    }

    /**
     * Replaces [file] in one step, or throws and leaves it as it was. Not android.util.AtomicFile: it
     * only logs a failed sync or rename.
     */
    fun write(file: File, content: ByteArray) {
        val temporary = File(asideDir(), file.name + TEMPORARY)
        try {
            temporary.outputStream().use {
                it.write(content)
                it.fd.sync()
            }
            keepingCopy(file) { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        } finally {
            temporary.delete()
        }
    }

    /** Puts [from] in the place of [to] in one step, or throws and leaves both as they were. */
    fun move(from: File, to: File) =
        keepingCopy(to) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }

    /** Throws when [file] is still there. */
    fun delete(file: File) = keepingCopy(file) { Files.deleteIfExists(file.toPath()) }

    private fun keepingCopy(file: File, change: () -> Unit) {
        val copy = File(asideDir(), "${file.name}.${System.currentTimeMillis()}$UNREADABLE")
        try {
            if (file in unread && file.exists()) {
                copy.outputStream().use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    out.fd.sync()
                }
            }
            change()
        } catch (e: Exception) {
            copy.delete() // the original is still in its place
            throw e
        }
        unread -= file
    }

    companion object {
        const val TEMPORARY = ".tmp"
        const val UNREADABLE = ".unreadable"
    }
}
