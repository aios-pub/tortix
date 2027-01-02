package dev.tortix.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.tortix.app.BuildConfig
import dev.tortix.app.R
import dev.tortix.app.runtime.TortixRuntime
import dev.tortix.app.runtime.Settings as AppSettings
import kotlinx.coroutines.delay

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.0f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: TortixViewModel = viewModel(), autoStart: Boolean = false, importPath: String? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    val installed by vm.installed.collectAsStateWithLifecycle()
    val version by vm.installedVersion.collectAsStateWithLifecycle()
    val installState by vm.installState.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    var showLogs by rememberSaveable { mutableStateOf(false) }
    var showViewer by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var imageUrl by rememberSaveable { mutableStateOf(vm.settings.imageUrl) }
    var sessionMode by remember { mutableStateOf(vm.sessionMode) }
    var storageGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        storageGranted = result[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::installFrom)
    }

    // Image path handed over by `adb shell am start --es image_path ...`.
    LaunchedEffect(importPath) {
        importPath?.let(vm::importFromPath)
    }
    // Boot straight into the desktop when launched as the home screen.
    LaunchedEffect(autoStart, installed, sessionMode) {
        val needsX11 = sessionMode == AppSettings.MODE_DESKTOP
        if (autoStart && installed && (!needsX11 || vm.x11Installed)) {
            vm.start()
        }
    }
    // Keep the screen on while Linux runs: the desktop is unusable otherwise.
    LaunchedEffect(state) {
        if (state is TortixRuntime.State.Running) {
            view.keepScreenOn = true
            if (autoStart && sessionMode == AppSettings.MODE_DESKTOP) vm.openDesktop()
            // In-app display: take over the screen with the built-in viewer.
            if (sessionMode == AppSettings.MODE_APP) showViewer = true
        } else {
            view.keepScreenOn = false
            showViewer = false
        }
        // Startup failure: auto-expand the log card so the cause is visible
        // instead of a silent failure.
        if (state is TortixRuntime.State.Failed) showLogs = true
    }
    LaunchedEffect(installState) {
        if (installState is InstallState.Done) vm.start()
    }

    // The in-app desktop takes the whole window (landscape, no system bars);
    // the top bar returns together with the settings.
    val viewerOpen = showViewer && sessionMode == AppSettings.MODE_APP

    Scaffold(
        topBar = {
            if (!viewerOpen) {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.SemiBold) },
                    actions = {
                        TextButton(onClick = { showLogs = !showLogs }) { Text(stringResource(R.string.logs_title)) }
                    },
                )
            }
        },
    ) { padding ->
        if (viewerOpen) {
            // Fullscreen in-app desktop; the viewer's back button returns here
            // without stopping Linux, so the Web address below stays copyable.
            VncScreen(onExit = { showViewer = false }, diagnose = vm::vncDiagnostics)
            return@Scaffold
        }
        // The log card sits below the (long) settings card: without scrolling to
        // it, toggling 日志 looks like a dead button.
        val installCardVisible = !installed || installState.busy || installState is InstallState.Failed
        val logIndex = if (installCardVisible) 2 else 1
        LaunchedEffect(showLogs) {
            if (showLogs) runCatching { listState.animateScrollToItem(logIndex) }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                StatusCard(
                    state, installed, version,
                    sessionMode = sessionMode,
                    webUrl = vm.webUrl,
                    onStart = vm::start,
                    onStop = vm::stop,
                    onOpenDesktop = vm::openDesktop,
                    onOpenWeb = vm::openWebDesktop,
                    onShowDesktop = { showViewer = true },
                )
            }
            if (installCardVisible) {
                item {
                    InstallCard(
                        installState = installState,
                        imageUrl = imageUrl,
                        onImageUrlChange = { imageUrl = it },
                        onPick = { pickImage.launch(arrayOf("*/*")) },
                        onDownload = { vm.downloadAndInstall(imageUrl) },
                        onCancel = vm::cancelInstall,
                    )
                }
            }
            item {
                SettingsCard(
                    vm, storageGranted, sessionMode,
                    onSessionMode = { sessionMode = it },
                    onRequestStorage = { permissionLauncher.launch(STORAGE_PERMISSIONS) },
                )
            }
            if (showLogs) {
                item { LogCard(log) }
            }
            item {
                Text(
                    stringResource(R.string.about_text, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}

private val STORAGE_PERMISSIONS = arrayOf(
    Manifest.permission.READ_EXTERNAL_STORAGE,
    Manifest.permission.WRITE_EXTERNAL_STORAGE,
)

@Composable
private fun StatusCard(
    state: TortixRuntime.State,
    installed: Boolean,
    version: String?,
    sessionMode: String,
    webUrl: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenDesktop: () -> Unit,
    onOpenWeb: () -> Unit,
    onShowDesktop: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state is TortixRuntime.State.Starting || state is TortixRuntime.State.Stopping) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when (state) {
                            is TortixRuntime.State.Idle -> stringResource(if (installed) R.string.state_stopped else R.string.state_not_installed)
                            is TortixRuntime.State.Starting -> stringResource(R.string.state_starting)
                            is TortixRuntime.State.Running -> stringResource(R.string.state_running)
                            is TortixRuntime.State.Stopping -> stringResource(R.string.state_stopping)
                            is TortixRuntime.State.Stopped -> stringResource(R.string.state_stopped)
                            is TortixRuntime.State.Failed -> stringResource(R.string.state_failed, state.message)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (state is TortixRuntime.State.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                    if (installed && version != null) {
                        Text(
                            stringResource(R.string.installed_version, version, "Debian 13"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val busy = state is TortixRuntime.State.Starting || state is TortixRuntime.State.Stopping
                if (state is TortixRuntime.State.Running) {
                    when (sessionMode) {
                        AppSettings.MODE_WEB -> ActionButton(true, Modifier.weight(1f), onClick = onOpenWeb, label = stringResource(R.string.action_open_web))
                        // The viewer usually covers this card already; the button brings it
                        // back after the user backed out to reach the Web address below.
                        AppSettings.MODE_APP -> ActionButton(true, Modifier.weight(1f), onClick = onShowDesktop, label = stringResource(R.string.action_open_desktop))
                        AppSettings.MODE_DESKTOP -> ActionButton(true, Modifier.weight(1f), onClick = onOpenDesktop, label = stringResource(R.string.action_open_desktop))
                    }
                    ActionButton(false, Modifier.weight(1f), enabled = !busy, onClick = onStop, label = stringResource(R.string.action_stop))
                } else {
                    ActionButton(true, Modifier.weight(1f), enabled = installed && !busy, onClick = onStart, label = stringResource(R.string.action_start))
                }
            }
            if (state is TortixRuntime.State.Running && (sessionMode == AppSettings.MODE_WEB || sessionMode == AppSettings.MODE_APP)) {
                // The in-app session is the same browser-accessible desktop, so the
                // noVNC address stays valid and copyable in both modes.
                val clipboard = LocalClipboardManager.current
                var copied by remember { mutableStateOf(false) }
                LaunchedEffect(copied) {
                    if (copied) {
                        delay(2000)
                        copied = false
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(webUrl, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                    ActionButton(false, enabled = !copied, onClick = {
                        clipboard.setText(AnnotatedString(webUrl))
                        copied = true
                    }, label = stringResource(if (copied) R.string.copied_hint else R.string.action_copy_web))
                }
                Text(stringResource(R.string.web_url_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun InstallCard(
    installState: InstallState,
    imageUrl: String,
    onImageUrlChange: (String) -> Unit,
    onPick: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.action_install_image), style = MaterialTheme.typography.titleMedium)
            when (installState) {
                is InstallState.Downloading -> {
                    val p = installState
                    if (p.indeterminate) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { p.downloaded.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                    }
                    Text("${formatBytes(p.downloaded)} / ${if (p.indeterminate) "?" else formatBytes(p.total)}")
                    OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                }

                is InstallState.Extracting -> {
                    LinearProgressIndicator(progress = { installState.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.install_progress_extracting, installState.percent))
                    Text(installState.current, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                }

                is InstallState.Finalizing -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.install_progress_finalizing))
                }

                is InstallState.Failed -> {
                    Text(stringResource(R.string.install_failed, installState.message), color = MaterialTheme.colorScheme.error)
                }

                else -> Unit
            }
            if (!installState.busy) {
                Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_pick_image)) }
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = imageUrl,
                    onValueChange = onImageUrlChange,
                    label = { Text(stringResource(R.string.image_url_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = onDownload, enabled = imageUrl.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_download_image))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsCard(
    vm: TortixViewModel,
    storageGranted: Boolean,
    sessionMode: String,
    onSessionMode: (String) -> Unit,
    onRequestStorage: () -> Unit,
) {
    val context = LocalContext.current
    var keepAlive by remember { mutableStateOf(vm.settings.keepAlive) }
    var autostart by remember { mutableStateOf(vm.settings.autostart) }

    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                stringResource(R.string.settings_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            Text(stringResource(R.string.session_mode_title), style = MaterialTheme.typography.titleSmall)
            // Whole chips wrap to a new line when they don't fit; never a label
            // mid-word ("Services\nonly") and never a truncated one.
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((mode, label) in SESSION_MODE_LABELS) {
                    FilterChip(
                        selected = sessionMode == mode,
                        onClick = {
                            onSessionMode(mode)
                            vm.setSessionMode(mode)
                        },
                        label = { Text(stringResource(label), maxLines = 1, softWrap = false) },
                    )
                }
            }
            Text(
                stringResource(
                    when (sessionMode) {
                        AppSettings.MODE_WEB -> R.string.session_mode_web_desc
                        AppSettings.MODE_NONE -> R.string.session_mode_none_desc
                        // App 内显示 is the default; a legacy stored "desktop" value
                        // (Termux:X11, removed) also falls here and reads the same text.
                        else -> R.string.session_mode_app_desc
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            // "启动后打开桌面" is gone: the in-app viewer opens by itself and the
            // browser modes open nothing at start.
            SwitchRow(stringResource(R.string.settings_autostart), stringResource(R.string.settings_autostart_desc), autostart) { v ->
                autostart = v
                vm.settings.autostart = v
            }
            SwitchRow(stringResource(R.string.settings_keep_alive), stringResource(R.string.settings_keep_alive_desc), keepAlive) { v ->
                keepAlive = v
                vm.setKeepAlive(v)
            }


            if (!storageGranted) {
                TextButton(onClick = onRequestStorage) { Text(stringResource(R.string.settings_storage_permission)) }
            }
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
            }) { Text(stringResource(R.string.settings_set_as_home)) }
        }
    }
}

private val SESSION_MODE_LABELS = listOf(
    AppSettings.MODE_APP to R.string.session_mode_app,
    AppSettings.MODE_WEB to R.string.session_mode_web,
    AppSettings.MODE_NONE to R.string.session_mode_none,
)

@Composable
private fun SwitchRow(title: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}

/** Action button with a tight single-line label: long Chinese labels
 *  ("在浏览器中打开") must not wrap mid-word in the two-button rows. */
@Composable
private fun ActionButton(
    primary: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    label: String,
) {
    val padding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
    if (primary) {
        Button(onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = padding) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = padding) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}

@Composable
private fun LogCard(log: String) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            text = log.ifBlank { stringResource(R.string.logs_empty) },
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(16.dp),
        )
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
