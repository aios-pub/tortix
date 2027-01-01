package dev.tortix.app.install

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.tortix.app.runtime.TortixDirs
import dev.tortix.app.util.Fs
import dev.tortix.app.util.Logger
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.compress.utils.CountingInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties

sealed interface InstallProgress {
    data class Extracting(val percent: Int, val current: String) : InstallProgress
    data object Finalizing : InstallProgress
}

class InstallException(message: String, cause: Throwable? = null) : Exception(message, cause)
class InstallCancelled : Exception("installation cancelled")

/**
 * Installs a rootfs image (a tar archive, optionally zstd- or gzip-compressed, with
 * no top-level directory) into `dirs.rootfs`.
 *
 * The archive is unpacked into a staging directory first and swapped into place at the
 * end, so an interrupted or failing install never destroys a working system. File
 * modes and symbolic links are reproduced with raw syscalls; special files are
 * skipped because an Android app cannot create them.
 */
object RootfsInstaller {
    private const val RELEASE_FILE = "etc/tortix-release"
    private const val INIT_FILE = "usr/bin/tortix-init"
    private const val PERM_MASK = 0b111_111_111 // rwxrwxrwx, without set-uid/sticky bits
    private const val PROGRESS_INTERVAL_MS = 200L

    fun isInstalled(dirs: TortixDirs): Boolean =
        File(dirs.rootfs, RELEASE_FILE).isFile && File(dirs.rootfs, INIT_FILE).isFile

    /** VERSION= from /etc/tortix-release, or null when nothing is installed. */
    fun installedVersion(dirs: TortixDirs): String? = readVersion(File(dirs.rootfs, RELEASE_FILE))

    private fun readVersion(release: File): String? {
        if (!release.isFile) return null
        return release.readLines().firstOrNull { it.startsWith("VERSION=") }
            ?.substringAfter("VERSION=")?.trim()?.trim('"')
    }

    fun installedInfo(dirs: TortixDirs): Properties = Properties().apply {
        if (dirs.imageInfo.isFile) dirs.imageInfo.inputStream().use { load(it) }
    }

    /**
     * Unpacks [image]. [expectedSha256] (hex) is checked against the archive when not
     * null. Returns the SHA-256 of the installed archive.
     */
    fun install(
        dirs: TortixDirs,
        image: File,
        expectedSha256: String?,
        isCancelled: () -> Boolean = { false },
        onProgress: (InstallProgress) -> Unit = {},
    ): String {
        if (!image.isFile) throw InstallException("image file not found: ${image.path}")
        val staging = File(dirs.root, "rootfs.new")
        val previous = File(dirs.root, "rootfs.old")
        try {
            Fs.deleteTree(staging)
            Fs.deleteTree(previous)
            staging.mkdirs()

            val sha256 = extract(image, staging, isCancelled, onProgress)
            if (expectedSha256 != null && !sha256.equals(expectedSha256, ignoreCase = true)) {
                throw InstallException(
                    "checksum mismatch: image is $sha256, expected ${expectedSha256.lowercase()}",
                )
            }
            onProgress(InstallProgress.Finalizing)
            if (!File(staging, INIT_FILE).isFile) {
                throw InstallException("image does not contain /$INIT_FILE; is it an tortix image?")
            }

            val info = Properties().apply {
                setProperty("sha256", sha256)
                setProperty("size", image.length().toString())
                setProperty("installedAt", System.currentTimeMillis().toString())
                setProperty("image", image.name)
                readVersion(File(staging, RELEASE_FILE))?.let { setProperty("version", it) }
            }
            if (dirs.rootfs.exists()) {
                if (!dirs.rootfs.renameTo(previous)) throw InstallException("cannot move the old system aside")
            }
            if (!staging.renameTo(dirs.rootfs)) {
                previous.renameTo(dirs.rootfs)
                throw InstallException("cannot move the new system into place")
            }
            dirs.imageInfo.outputStream().use { info.store(it, "tortix image") }
            Fs.deleteTree(previous)
            Logger.i("installed ${image.name} (sha256 $sha256)")
            return sha256
        } catch (e: Exception) {
            Fs.deleteTree(staging)
            throw e
        }
    }

    fun uninstall(dirs: TortixDirs) {
        Fs.deleteTree(dirs.rootfs)
        Fs.deleteTree(File(dirs.root, "rootfs.new"))
        Fs.deleteTree(File(dirs.root, "rootfs.old"))
        dirs.imageInfo.delete()
    }

    private fun extract(
        image: File,
        into: File,
        isCancelled: () -> Boolean,
        onProgress: (InstallProgress) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(image).use { raw ->
            val counting = CountingInputStream(DigestInputStream(BufferedInputStream(raw, 1 shl 16), digest))
            val decompressed: InputStream = when (image.extension.lowercase()) {
                "zst" -> ZstdCompressorInputStream(counting)
                "gz" -> GzipCompressorInputStream(counting)
                "tar" -> counting
                else -> throw InstallException("unsupported image format: ${image.name}")
            }
            TarArchiveInputStream(BufferedInputStream(decompressed, 1 shl 20)).use { tar ->
                unpack(tar, into, { counting.bytesRead }, image.length(), isCancelled, onProgress)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unpack(
        tar: TarArchiveInputStream,
        into: File,
        compressedBytes: () -> Long,
        totalBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (InstallProgress) -> Unit,
    ) {
        val root = into.canonicalPath
        // Directory modes are applied after their contents, in deepest-first order, so a
        // read-only directory can never block the extraction of its own children.
        val dirModes = mutableListOf<Pair<File, Int>>()
        var lastReport = 0L
        var count = 0
        while (true) {
            val entry = tar.nextEntry ?: break
            if (count++ % 256 == 0 && isCancelled()) throw InstallCancelled()
            val rel = entry.name.removePrefix("./").removePrefix("/")
            if (rel.isEmpty() || rel == ".") continue
            val target = File(into, rel)
            val canonical = target.canonicalPath
            if (canonical != root && !canonical.startsWith("$root/")) {
                throw InstallException("refusing to extract outside the system: ${entry.name}")
            }
            try {
                when {
                    entry.isDirectory -> {
                        target.mkdirs()
                        dirModes += target to (entry.mode and PERM_MASK)
                    }

                    entry.isSymbolicLink -> {
                        target.parentFile?.mkdirs()
                        Fs.forceSymlink(entry.linkName, target)
                    }

                    entry.isLink -> {
                        target.parentFile?.mkdirs()
                        val source = File(into, entry.linkName.removePrefix("./").removePrefix("/"))
                        Fs.deleteTree(target)
                        try {
                            Os.link(source.absolutePath, target.absolutePath)
                        } catch (e: ErrnoException) {
                            // Android 11+ SELinux denies hard links to every untrusted app
                            // (avc: denied { link }), whatever the target SDK: copy instead.
                            if (e.errno != OsConstants.EACCES && e.errno != OsConstants.EPERM) throw e
                            Logger.i("hard links are not allowed here, copying ${entry.name}")
                            val mode = Os.stat(source.absolutePath).st_mode and PERM_MASK
                            FileInputStream(source).use { input ->
                                FileOutputStream(target).use { out -> input.copyTo(out) }
                            }
                            Os.chmod(target.absolutePath, mode)
                            target.setLastModified(source.lastModified())
                        }
                    }

                    entry.isFile -> {
                        target.parentFile?.mkdirs()
                        Fs.deleteTree(target)
                        FileOutputStream(target).use { out -> tar.copyTo(out) }
                        Os.chmod(target.absolutePath, entry.mode and PERM_MASK)
                        target.setLastModified(entry.lastModifiedDate.time)
                    }

                    else -> Logger.d("skipping special file ${entry.name}")
                }
            } catch (e: Exception) {
                throw InstallException("cannot extract ${entry.name}: $e", e)
            }
            val now = System.currentTimeMillis()
            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                lastReport = now
                val done = compressedBytes()
                val percent = if (totalBytes > 0) (done * 100 / totalBytes).toInt().coerceIn(0, 100) else 0
                onProgress(InstallProgress.Extracting(percent, rel))
            }
        }
        for ((dir, mode) in dirModes.sortedByDescending { it.first.path.length }) {
            try {
                Os.chmod(dir.absolutePath, if (mode == 0) 0b111_101_101 else mode)
            } catch (e: Exception) {
                throw InstallException("cannot set mode on $dir: $e", e)
            }
        }
    }
}
