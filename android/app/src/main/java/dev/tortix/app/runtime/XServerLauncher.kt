package dev.tortix.app.runtime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.tortix.app.util.Logger
import java.io.File

/**
 * Starts the Termux:X11 X server inside this app's process space and opens its
 * display activity.
 *
 * Termux:X11 is a separate GPLv3 app. Its APK contains the server entry point
 * (`com.termux.x11.CmdEntryPoint`); launched through `app_process` with the APK on
 * the class path, the server runs as part of *our* process group, puts its socket in
 * `TMPDIR/.X11-unix`, and brings up its own display activity through a broadcast.
 * Nothing from it is linked into this app; only the standard X11 protocol and the
 * documented start-up sequence are used.
 */
class XServerLauncher(private val context: Context, private val dirs: TortixDirs) {
    private var process: Process? = null

    fun isInstalled(): Boolean = apkPath() != null

    fun apkPath(): String? = try {
        context.packageManager.getApplicationInfo(PACKAGE, 0).sourceDir
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    fun socketPath(display: Int = 0): File = File(dirs.tmp, ".X11-unix/X$display")

    fun isRunning(display: Int = 0): Boolean = socketPath(display).exists()

    /**
     * Starts the server if its socket is not there yet. Blocks until the socket shows
     * up or the server dies; call from a background thread.
     */
    fun start(display: Int = 0, extraArgs: List<String> = emptyList(), env: Map<String, String> = emptyMap()): Result<Unit> {
        if (isRunning(display)) {
            Logger.i("X server already running on :$display")
            return Result.success(Unit)
        }
        val apk = apkPath() ?: return Result.failure(IllegalStateException("Termux:X11 is not installed"))
        // Same invocation as Termux's own termux-x11 loader, with our socket directory.
        val cmd = listOf(
            "/system/bin/app_process",
            "-Xnoimage-dex2oat",
            "/",
            "--nice-name=tortix-x11 com.termux.x11",
            ENTRY_POINT,
            ":$display",
        ) + extraArgs
        val pb = ProcessBuilder(cmd)
        pb.environment().apply {
            put("CLASSPATH", apk)
            put("TMPDIR", dirs.tmp.absolutePath)
            put("XDG_RUNTIME_DIR", dirs.tmp.absolutePath)
            env.forEach { (k, v) -> put(k, v) }
        }
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(dirs.x11Log))
        val p = try {
            pb.start()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        process = p
        Logger.i("starting X server: ${cmd.joinToString(" ")}")

        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isRunning(display)) {
                Logger.i("X server up on :$display")
                return Result.success(Unit)
            }
            if (!p.isAlive) {
                return Result.failure(IllegalStateException("X server exited with status ${p.exitValue()}"))
            }
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result.failure(e)
            }
        }
        return Result.failure(IllegalStateException("X server did not create ${socketPath(display).path} within ${START_TIMEOUT_MS / 1000}s"))
    }

    fun stop() {
        process?.let { p ->
            if (p.isAlive) {
                Logger.i("stopping X server")
                p.destroy()
                try {
                    p.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        process = null
    }

    /** Brings the display window to the front. Returns false if Termux:X11 cannot be opened. */
    fun openDisplayActivity(): Boolean = try {
        val intent = Intent(Intent.ACTION_MAIN).setClassName(PACKAGE, ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        Logger.w("cannot open Termux:X11 activity: $e")
        false
    }

    companion object {
        const val PACKAGE = "com.termux.x11"
        const val ENTRY_POINT = "com.termux.x11.CmdEntryPoint"
        const val ACTIVITY = "com.termux.x11.MainActivity"
        const val DOWNLOAD_URL = "https://github.com/termux/termux-x11/releases/tag/nightly"
        private const val START_TIMEOUT_MS = 20_000L
    }
}
