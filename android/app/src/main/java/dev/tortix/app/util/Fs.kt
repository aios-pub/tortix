package dev.tortix.app.util

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/** File operations that need to stay symlink-safe; Kotlin's deleteRecursively follows links. */
object Fs {
    fun isSymlink(path: File): Boolean = try {
        OsConstants.S_ISLNK(Os.lstat(path.absolutePath).st_mode)
    } catch (e: ErrnoException) {
        false
    }

    /** Deletes a file or directory tree without ever following symbolic links. */
    fun deleteTree(root: File) {
        if (!existsNoFollow(root)) return
        if (isSymlink(root) || root.isFile) {
            try {
                Os.remove(root.absolutePath)
            } catch (e: ErrnoException) {
                // Already gone is fine; anything else is a real failure.
                if (e.errno != OsConstants.ENOENT) throw IOException("cannot delete $root: $e")
            }
            return
        }
        root.listFiles()?.forEach { deleteTree(it) }
        if (!root.delete()) throw IOException("cannot delete $root")
    }

    private fun existsNoFollow(path: File): Boolean = try {
        Os.lstat(path.absolutePath)
        true
    } catch (e: ErrnoException) {
        false
    }

    /** Replaces [link] with a symbolic link to [target], whatever it was before. */
    fun forceSymlink(target: String, link: File) {
        deleteTree(link)
        Os.symlink(target, link.absolutePath)
    }
}
