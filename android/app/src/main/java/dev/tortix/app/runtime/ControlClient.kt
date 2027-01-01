package dev.tortix.app.runtime

import android.net.LocalSocket
import android.net.LocalSocketAddress
import dev.tortix.app.util.Logger
import java.io.File

/** Talks to tortix-init's control socket: the same protocol as `tortixctl`. */
object ControlClient {
    private fun socketFile(dirs: TortixDirs): File = File(dirs.run, "init.sock")

    fun isReachable(dirs: TortixDirs): Boolean {
        val socket = socketFile(dirs)
        if (!socket.exists()) return false
        return try {
            command(dirs, "ping", timeoutMs = 1500) == "pong"
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Sends one command and returns the reply without the trailing newline.
     * @throws java.io.IOException if tortix is not running or the connection fails
     */
    fun command(dirs: TortixDirs, cmd: String, timeoutMs: Long = 5000): String {
        val socket = LocalSocket()
        try {
            // The socket fd only exists after connect(); setSoTimeout() before it throws
            // "socket not created" on Android. The default namespace of LocalSocketAddress
            // is the abstract one -- tortix-init's socket is a file.
            val address = LocalSocketAddress(socketFile(dirs).absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
            socket.connect(address)
            socket.soTimeout = timeoutMs.toInt()
            socket.outputStream.write(cmd.trim().toByteArray())
            socket.outputStream.write('\n'.code)
            socket.outputStream.flush()
            socket.shutdownOutput()
            val reply = socket.inputStream.bufferedReader().use { it.readText() }
            Logger.d("ctl $cmd -> ${reply.trim()}")
            return reply.trim()
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Asks tortix-init to end the session and stop every service. */
    fun shutdown(dirs: TortixDirs): Boolean = try {
        command(dirs, "shutdown", timeoutMs = 3000)
        true
    } catch (e: Exception) {
        Logger.w("graceful shutdown failed: $e")
        false
    }
}
