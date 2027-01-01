package dev.tortix.app.install

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class DownloadCancelled : Exception("download cancelled")

/**
 * Downloads a rootfs image over HTTP(S) with resume support. Blocking; call from a
 * background thread.
 */
object ImageDownloader {
    class Progress(val downloaded: Long, val total: Long) {
        val indeterminate: Boolean get() = total <= 0
    }

    /** The file name the URL points at, or a fallback derived from the path. */
    fun fileNameFor(url: String): String {
        val path = runCatching { URL(url).path }.getOrDefault("")
        return path.substringAfterLast('/').ifBlank { "tortix-image.tar.zst" }
    }

    fun download(
        url: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {},
    ) {
        dest.parentFile?.mkdirs()
        val part = File(dest.path + ".part")
        var from = if (part.isFile) part.length() else 0L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            throw IOException("cannot reach $url: $e", e)
        }
        when (code) {
            HttpURLConnection.HTTP_OK -> from = 0L // server ignored the range: start over
            HttpURLConnection.HTTP_PARTIAL -> Unit
            else -> throw IOException("HTTP $code for $url")
        }
        val length = conn.contentLengthLong
        val total = if (length >= 0) from + length else -1L
        if (from == 0L && part.exists()) part.delete()
        var copied = from
        var lastReport = 0L
        conn.inputStream.use { input ->
            FileOutputStream(part, from > 0).use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    if (isCancelled()) throw DownloadCancelled()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                    val now = System.currentTimeMillis()
                    if (now - lastReport > 250) {
                        lastReport = now
                        onProgress(Progress(copied, total))
                    }
                }
                out.flush()
            }
        }
        if (total > 0 && copied != total) {
            throw IOException("download incomplete: $copied of $total bytes")
        }
        if (!part.renameTo(dest)) {
            part.delete()
            throw IOException("cannot move the downloaded image into place")
        }
        onProgress(Progress(copied, copied))
    }

    /** Fetches a small text resource such as a `.sha256` sidecar; null when unavailable. */
    fun fetchText(url: String, maxBytes: Int = 8192): String? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(1024)
                while (sb.length < maxBytes) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
        } catch (e: IOException) {
            null
        }
    }

    /** First 64-hex-digit token of a checksum file, or null. */
    fun parseSha256(text: String): String? =
        Regex("[0-9a-fA-F]{64}").find(text)?.value?.lowercase()
}
