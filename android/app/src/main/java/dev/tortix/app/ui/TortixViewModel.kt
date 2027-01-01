package dev.tortix.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tortix.app.install.DownloadCancelled
import dev.tortix.app.install.ImageDownloader
import dev.tortix.app.install.InstallCancelled
import dev.tortix.app.install.RootfsInstaller
import dev.tortix.app.runtime.TortixRuntime
import dev.tortix.app.service.TortixService
import dev.tortix.app.R
import dev.tortix.app.util.Logger
import rikka.shizuku.Shizuku
import dev.tortix.app.TortixFixServiceImpl
import dev.tortix.app.TortixFixService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

sealed interface InstallState {
    data object Idle : InstallState
    data class Downloading(val downloaded: Long, val total: Long, val indeterminate: Boolean) : InstallState
    data class Extracting(val percent: Int, val current: String) : InstallState
    data object Finalizing : InstallState
    data class Done(val version: String?) : InstallState
    data class Failed(val message: String) : InstallState

    val busy: Boolean get() = this is Downloading || this is Extracting || this is Finalizing
}

class TortixViewModel(app: Application) : AndroidViewModel(app) {
    private val runtime = TortixRuntime.get(app)
    val state: StateFlow<TortixRuntime.State> = runtime.state
    val settings = runtime.settings

    val installed = MutableStateFlow(RootfsInstaller.isInstalled(runtime.dirs))
    val installedVersion = MutableStateFlow(RootfsInstaller.installedVersion(runtime.dirs))
    val installState = MutableStateFlow<InstallState>(InstallState.Idle)

    private val cancelFlag = AtomicBoolean(false)
    private var installJob: Job? = null
    private var handledImportPath: String? = null

    /** Last lines of the tortix-init and X server logs, refreshed about once a second. */
    val log: StateFlow<String> = flow {
        while (true) {
            emit(readLogs())
            delay(1000)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    val x11Installed: Boolean get() = runtime.xServer.isInstalled()

    /** One-tap Termux:X11 installer: fetches the arm64 nightly APK from the
     * upstream GitHub release and hands it to the system package installer. */
    private val NIGHTLY_API =
        "https://api.github.com/repos/termux/termux-x11/releases/tags/nightly"

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQUEST_CODE && grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                fixPhantomViaShizuku()
            }
        }

    init {
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
    }

    override fun onCleared() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onCleared()
    }

    /** Runs the phantom-process fix through Shizuku (user-started adb identity). */
    fun fixPhantomViaShizuku() {
        val ctx = getApplication<Application>()
        if (!Shizuku.pingBinder()) {
            _companionStatus.value = ctx.getString(R.string.shizuku_not_running)
            return
        }
        if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
            _companionStatus.value = ctx.getString(R.string.shizuku_grant_hint)
            return
        }
        _companionBusy.value = true
        _companionStatus.value = ctx.getString(R.string.shizuku_running)
        val args = Shizuku.UserServiceArgs(
            android.content.ComponentName(ctx, TortixFixServiceImpl::class.java)
        ).processNameSuffix("phantom_fix").version(1)
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName?, binder: android.os.IBinder?) {
                try {
                    val svc = TortixFixService.Stub.asInterface(binder)
                    val result = svc.applyFix()
                    _companionStatus.value = ctx.getString(R.string.shizuku_done) + "\n" + result
                    ctx.unbindService(this)
                } catch (e: Exception) {
                    _companionStatus.value = e.message ?: e.toString()
                    ctx.unbindService(this)
                } finally {
                    _companionBusy.value = false
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName?) {}
        }
        Shizuku.bindUserService(args, connection)
    }

    private val _companionBusy = MutableStateFlow(false)
    val companionBusy: StateFlow<Boolean> = _companionBusy.asStateFlow()
    private val _companionStatus = MutableStateFlow<String?>(null)
    val companionStatus: StateFlow<String?> = _companionStatus.asStateFlow()

    fun installTermuxX11() {
        if (_companionBusy.value) return
        _companionBusy.value = true
        _companionStatus.value = getApplication<Application>().getString(R.string.x11_fetching)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ctx = getApplication<Application>()
                val dir = File(ctx.getExternalFilesDir("companion") ?: ctx.filesDir, "companion").apply { mkdirs() }
                val dest = File(dir, "termux-x11-arm64.apk")
                val json = ImageDownloader.fetchText(NIGHTLY_API)
                    ?: throw IllegalStateException("cannot list Termux:X11 nightly assets")
                // Nightly assets are per-ABI APKs; prefer a signed installable arm64 one.
                val candidates = Regex("\"browser_download_url\":\\s*\"([^\"]*arm64-v8a[^\"]*\\.apk)\"")
                    .findAll(json).map { it.groupValues[1] }.toList()
                val url = candidates.firstOrNull { !it.contains("unsigned") }
                    ?: candidates.firstOrNull()
                    ?: throw IllegalStateException("no arm64-v8a APK asset in the nightly release")
                ImageDownloader.download(url, dest, isCancelled = { false },
                    onProgress = { p ->
                        val pct = if (p.indeterminate) "" else " ${p.downloaded * 100 / maxOf(1L, p.total)}%"
                        _companionStatus.value = ctx.getString(R.string.x11_downloading) + pct
                    })
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    ctx, ctx.packageName + ".files", dest)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                _companionStatus.value = null
            } catch (e: Exception) {
                _companionStatus.value = e.message ?: e.toString()
            } finally {
                _companionBusy.value = false
            }
        }
    }
    val sessionMode: String get() = runtime.sessionMode
    val webUrl: String get() = runtime.webUrl

    fun start() = TortixService.start(getApplication())
    fun stop() = TortixService.stop(getApplication())
    fun openDesktop() {
        runtime.xServer.openDisplayActivity()
    }

    /** Opens the noVNC page in a browser on the device. */
    fun openWebDesktop() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { getApplication<Application>().startActivity(intent) }
            .onFailure { Logger.w("cannot open a browser: $it") }
    }

    fun setSessionMode(mode: String) {
        settings.sessionMode = mode
    }

    fun setKeepAlive(value: Boolean) {
        settings.keepAlive = value
        if (runtime.isRunning) TortixService.start(getApplication()) // re-evaluates the wake lock
    }

    fun refreshInstalled() {
        installed.value = RootfsInstaller.isInstalled(runtime.dirs)
        installedVersion.value = RootfsInstaller.installedVersion(runtime.dirs)
    }

    /** Installs an image the user picked with the system file picker, or a plain file path. */
    fun installFrom(uri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        val name = if (uri.scheme == "file") {
            uri.lastPathSegment ?: "tortix-image.tar.zst"
        } else {
            val projection = arrayOf<String>(OpenableColumns.DISPLAY_NAME)
            val cursor = resolver.query(uri, projection, null, null, null)
            cursor?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "tortix-image.tar.zst"
        }
        if (runtime.isRunning) {
            installState.value = InstallState.Failed(getApplication<Application>().getString(dev.tortix.app.R.string.install_needs_stop))
            return
        }
        runtime.dirs.ensure() // a fresh install has no directories yet
        installJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val staging = File(runtime.dirs.images, "import-$name")
                installState.value = InstallState.Downloading(0, -1, true)
                val input = resolver.openInputStream(uri) ?: throw IllegalStateException("cannot read $uri")
                staging.outputStream().use { out -> input.copyTo(out) }
                input.close()
                install(staging, expectedSha256 = null)
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Imports the image named in the activity's `image_path` extra, once per path. */
    fun importFromPath(path: String) {
        if (handledImportPath == path) return
        handledImportPath = path
        installFrom(Uri.fromFile(File(path)))
    }

    /** Downloads an image over HTTP(S) and installs it; tries the `.sha256` sidecar. */
    fun downloadAndInstall(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        settings.imageUrl = trimmed
        val name = ImageDownloader.fileNameFor(trimmed)
        val target = File(runtime.dirs.images, name)
        runtime.dirs.ensure()
        installJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val sha = ImageDownloader.fetchText("$trimmed.sha256")?.let { ImageDownloader.parseSha256(it) }
                ImageDownloader.download(
                    trimmed, target,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { p -> installState.value = InstallState.Downloading(p.downloaded, p.total, p.indeterminate) },
                )
                install(target, sha)
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun cancelInstall() {
        cancelFlag.set(true)
    }

    fun dismissInstallResult() {
        if (!installState.value.busy) installState.value = InstallState.Idle
    }

    private suspend fun install(image: File, expectedSha256: String?) {
        cancelFlag.set(false)
        try {
            val sha = RootfsInstaller.install(
                runtime.dirs, image, expectedSha256,
                isCancelled = { cancelFlag.get() },
                onProgress = { p ->
                    installState.value = when (p) {
                        is dev.tortix.app.install.InstallProgress.Extracting -> InstallState.Extracting(p.percent, p.current)
                        dev.tortix.app.install.InstallProgress.Finalizing -> InstallState.Finalizing
                    }
                },
            )
            refreshInstalled()
            installState.value = InstallState.Done(RootfsInstaller.installedVersion(runtime.dirs))
            Logger.i("image installed: $sha")
        } catch (e: Exception) {
            throw e
        }
    }

    private fun fail(e: Exception) {
        val message = when (e) {
            is InstallCancelled, is DownloadCancelled -> return
            else -> e.message ?: e.javaClass.simpleName
        }
        Logger.e("install failed: $e")
        refreshInstalled()
        installState.value = InstallState.Failed(message)
    }

    private fun readLogs(): String {
        val parts = listOf(runtime.dirs.initLog, runtime.dirs.x11Log).mapNotNull { f ->
            if (!f.isFile || f.length() == 0L) return@mapNotNull null
            val tail = runCatching {
                f.inputStream().use { input ->
                    val size = f.length()
                    val skip = maxOf(0L, size - MAX_LOG_BYTES)
                    input.skip(skip)
                    input.bufferedReader().readText()
                }
            }.getOrDefault("")
            if (tail.isBlank()) null else "--- ${f.name} ---\n$tail"
        }
        return parts.joinToString("\n\n").trimEnd().lines().takeLast(MAX_LOG_LINES).joinToString("\n")
    }

    companion object {
        private const val SHIZUKU_REQUEST_CODE = 9001
        private const val MAX_LOG_BYTES = 48L * 1024
        private const val MAX_LOG_LINES = 160
    }
}
