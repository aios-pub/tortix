package dev.tortix.app.runtime

import android.app.Application
import android.net.ConnectivityManager
import android.os.Build
import android.view.WindowManager
import androidx.core.view.WindowInsetsCompat
import dev.tortix.app.install.RootfsInstaller
import dev.tortix.app.util.Fs
import dev.tortix.app.util.Logger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Owns the Linux userland process tree: prepares the Android-side files the userland
 * expects, starts the X server and proot, and stops everything again. One instance
 * per process, shared by the service and the UI.
 */
class TortixRuntime private constructor(private val app: Application) {
    val dirs = TortixDirs.from(app)
    val xServer = XServerLauncher(app, dirs)
    val settings = Settings(app)

    sealed interface State {
        data object Idle : State
        data object Starting : State
        data class Running(val pid: Long) : State
        data object Stopping : State
        data class Stopped(val exitCode: Int?) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 128)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val lock = Any()
    private var process: Process? = null
    private var wantRunning = false

    val isRunning: Boolean get() = _state.value is State.Running || _state.value is State.Starting

    fun start() {
        synchronized(lock) {
            if (isRunning) return
            wantRunning = true
            _state.value = State.Starting
        }
        Thread({ run() }, "tortix-runtime").start()
    }

    fun stop() {
        val p: Process?
        synchronized(lock) {
            if (!isRunning) return
            wantRunning = false
            _state.value = State.Stopping
            p = process
        }
        Thread({
            // Ask tortix-init first so the desktop can save its state and every
            // service is terminated properly; escalate after a grace period.
            ControlClient.shutdown(dirs)
            if (p != null && !p.waitFor(STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                Logger.w("tortix-init did not exit in time, killing the process tree")
                // A killed proot cannot run its own --kill-on-exit cleanup: the tracees
                // survive it, reparented to init. Collect them while proot still exists.
                val tree = UserlandProcesses.collect()
                p.destroyForcibly()
                tree.killAll()
                p.waitFor(3, TimeUnit.SECONDS)
            }
            xServer.stop()
            val code = runCatching { p?.exitValue() }.getOrNull()
            synchronized(lock) {
                process = null
                if (_state.value is State.Stopping) _state.value = State.Stopped(code)
            }
        }, "tortix-stop").start()
    }

    /**
     * Runs one command inside the userland through the same proot setup and returns
     * its combined output. Used for diagnostics such as `tortix-init check`.
     */
    fun exec(vararg command: String, timeoutMs: Long = 20_000): String {
        val cfg = config()
        prepareFiles(cfg)
        val cmd = ProotCommand.args(
            File(app.applicationInfo.nativeLibraryDir), dirs, cfg,
            command = command.toList(),
        )
        val pb = ProcessBuilder(cmd)
        pb.environment().putAll(ProotCommand.env(File(app.applicationInfo.nativeLibraryDir), dirs, cfg))
        val p = pb.start()
        val out = ByteArrayOutputStream()
        val reader = Thread({ p.inputStream.use { it.copyTo(out) } }, "tortix-exec-out")
        reader.start()
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            throw IllegalStateException("command timed out: ${command.joinToString(" ")}")
        }
        reader.join(2000)
        if (p.exitValue() != 0) {
            throw IllegalStateException("${command.firstOrNull()} failed with status ${p.exitValue()}: $out")
        }
        return out.toString("UTF-8").trim()
    }

    private fun run() {
        try {
            if (!RootfsInstaller.isInstalled(dirs)) {
                throw IllegalStateException("Linux system is not installed")
            }
            dirs.ensure()
            // A userland left behind by a killed app process would clash with the new one.
            UserlandProcesses.leftovers().killAll()
            var cfg = config()
            prepareFiles(cfg)
            var web = cfg.session == Settings.MODE_WEB
            val headless = cfg.session == "none" || cfg.session == "shell"
            if (!headless && !web && !xServer.isInstalled()) {
                // On-device desktop needs the Termux:X11 companion; without it the
                // web desktop is the zero-dependency fallback instead of a failure.
                log("Termux:X11 is not installed - falling back to the web desktop for this start")
                cfg = cfg.copy(session = Settings.MODE_WEB)
                web = true
            }
            if (!headless && !web) {
                if (!xServer.isInstalled()) {
                    throw IllegalStateException("Termux:X11 is not installed")
                }
                xServer.start(
                    display = 0,
                    extraArgs = listOf("-dpi", ProotCommand.x11Dpi(app.resources.displayMetrics.densityDpi).toString()),
                    env = mapOf(
                        // The X server lives outside the rootfs but needs its keymaps.
                        "XKB_CONFIG_ROOT" to File(dirs.rootfs, "usr/share/X11/xkb").absolutePath,
                    ),
                ).getOrThrow()
            }

            val nativeLibDir = File(app.applicationInfo.nativeLibraryDir)
            val cmd = ProotCommand.args(nativeLibDir, dirs, cfg)
            log("starting: ${cmd.joinToString(" ")}")
            val pb = ProcessBuilder(cmd)
            pb.environment().putAll(ProotCommand.env(nativeLibDir, dirs, cfg))
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(dirs.initLog))
            val p = pb.start()
            synchronized(lock) {
                process = p
                if (!wantRunning) {
                    p.destroy()
                    return
                }
                _state.value = State.Running(initPid())
            }
            if (web) log("web desktop: $webUrl (on the device itself, or after `adb forward tcp:$WEB_PORT tcp:$WEB_PORT`)")
            if (settings.openDesktopOnStart && !headless && !web) xServer.openDisplayActivity()

            val code = p.waitFor()
            val expected = !wantRunning
            synchronized(lock) { process = null }
            xServer.stop()
            _state.value = when {
                expected -> State.Stopped(code)
                code == 0 -> State.Stopped(0)
                else -> State.Failed("tortix-init exited with status $code (see the log)")
            }
        } catch (e: Exception) {
            log("start failed: $e")
            xServer.stop()
            synchronized(lock) { process = null }
            _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun config(): RuntimeConfig {
        val dns = dnsServers()
        return RuntimeConfig(
            display = ":0",
            lang = ProotCommand.langFor(Locale.getDefault()),
            hostname = ProotCommand.sanitizeHostname("${Build.MODEL}-${Build.USER.take(4)}"),
            dnsServers = if (dns.isEmpty()) RuntimeConfig().dnsServers else dns,
            // null leaves the choice to the image's tortix.conf, which says "desktop".
            session = if (settings.sessionMode == Settings.MODE_DESKTOP) null
            else if (settings.sessionMode == Settings.MODE_APP) Settings.MODE_WEB
            else settings.sessionMode,
        )
    }

    /** Session mode the next start uses; see [Settings.MODES]. */
    val sessionMode: String get() = settings.sessionMode

    /** Page of the web desktop: the touch-optimized client that tortix-init writes into
     * the userland (tap = left click, drag, long press = right click, two-finger scroll;
     * the desktop reshapes itself on rotation). websockify listens on 127.0.0.1 inside
     * the userland, which shares Android's network namespace, so the address is the same
     * on the device and on a computer after `adb forward tcp:6080 tcp:6080`. The query
     * connects at once and lets the server reshape the desktop to the browser window. */
    val webUrl: String get() = "http://127.0.0.1:$WEB_PORT/vnc.html?autoconnect=true&resize=remote&orient=landscape"

    /** Name servers of the active network; Android keeps them out of /etc/resolv.conf. */
    private fun dnsServers(): List<String> = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val link = cm?.getLinkProperties(cm.activeNetwork)
        link?.dnsServers?.map { it.hostAddress ?: "" }?.filter { it.isNotEmpty() } ?: emptyList()
    } catch (e: Exception) {
        Logger.w("cannot read DNS servers: $e")
        emptyList()
    }

    /** Writes the small Android-derived files the userland is bind-mounted onto. */
    private fun prepareFiles(cfg: RuntimeConfig) {
        dirs.ensure()
        File(dirs.run, "resolv.conf").writeText(ProotCommand.resolvConf(cfg.dnsServers))
        File(dirs.run, "hostname").writeText(cfg.hostname + "\n")
        File(dirs.tmp, ".X11-unix").mkdirs()

        // Time zone: point /etc/localtime at the zone Android is using.
        val zone = TimeZone.getDefault().id
        val zoneInfo = File(dirs.rootfs, "usr/share/zoneinfo/$zone")
        if (zoneInfo.isFile) {
            try {
                Fs.forceSymlink("/usr/share/zoneinfo/$zone", File(dirs.rootfs, "etc/localtime"))
                File(dirs.rootfs, "etc/timezone").writeText("$zone\n")
            } catch (e: Exception) {
                Logger.w("cannot set time zone: $e")
            }
        }

        // In-app viewer / web desktop: match the Xvnc geometry to this device's
        // screen (landscape) so the desktop maps 1:1 onto the panel. The viewer
        // keeps a bar below the desktop (the browser page doesn't): leave it out,
        // or the desktop is scaled down and letterboxed left and right.
        if (cfg.session == Settings.MODE_WEB) {
            val m = app.resources.displayMetrics
            var w = maxOf(m.widthPixels, m.heightPixels)
            var h = minOf(m.widthPixels, m.heightPixels)
            // displayMetrics leaves out the system bars and the camera cutout, which
            // the viewer does get (landscape, bars hidden, cutout kept clear): use
            // the real display bounds where the platform has them.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = app.getSystemService(WindowManager::class.java)?.maximumWindowMetrics
                val cutout = metrics?.windowInsets?.getInsets(WindowInsetsCompat.Type.displayCutout())
                if (metrics != null && cutout != null) {
                    val bounds = metrics.bounds
                    w = maxOf(bounds.width(), bounds.height())
                    h = minOf(bounds.width(), bounds.height())
                    // A cutout on the top edge in portrait ends up on the left or
                    // right once locked to landscape, and vice versa.
                    if (bounds.height() > bounds.width()) {
                        w -= cutout.top + cutout.bottom
                        h -= cutout.left + cutout.right
                    } else {
                        w -= cutout.left + cutout.right
                        h -= cutout.top + cutout.bottom
                    }
                }
            }
            val bar = if (settings.sessionMode == Settings.MODE_APP) {
                (VncClient.BAR_HEIGHT_DP * m.density).roundToInt()
            } else {
                0
            }
            h -= bar
            val conf = File(dirs.rootfs, "etc/tortix/tortix.conf")
            if (conf.isFile) {
                val lines = conf.readText().split("\n").toMutableList()
                val idx = lines.indexOfFirst { it.trimStart().startsWith("geometry =") }
                if (idx >= 0) {
                    lines[idx] = "geometry = \"${w}x${h}\""
                    conf.writeText(lines.joinToString("\n"))
                }
            }
        }

        // Font scaling derived from the display density; only our own file is rewritten.
        // The web desktop is rendered pixel by pixel into the browser, so it stays at 96 dpi.
        val dpi = if (cfg.session == Settings.MODE_WEB) 96 else ProotCommand.x11Dpi(app.resources.displayMetrics.densityDpi)
        val xresources = File(dirs.rootfs, "${cfg.home.removePrefix("/")}/.Xresources")
        val managed = "! tortix:managed"
        if (!xresources.isFile || xresources.useLines { lines -> lines.any { managed in it } }) {
            xresources.parentFile?.mkdirs()
            xresources.writeText(ProotCommand.xresources(dpi))
        }
    }

    private fun log(msg: String) {
        Logger.i(msg)
        _messages.tryEmit(msg)
    }

    /** tortix-init publishes its pid; Android's Process has no pid accessor. */
    private fun initPid(): Long = try {
        File(dirs.run, "init.pid").readText().trim().toLongOrNull() ?: -1L
    } catch (e: Exception) {
        -1L
    }

    companion object {
        private const val STOP_GRACE_SECONDS = 10L

        /** HTTP port of the web desktop; must match `[web] port` in the image's tortix.conf. */
        const val WEB_PORT = 6080

        @Volatile
        private var instance: TortixRuntime? = null

        fun get(app: Application): TortixRuntime = instance ?: synchronized(this) {
            instance ?: TortixRuntime(app).also { instance = it }
        }
    }
}
