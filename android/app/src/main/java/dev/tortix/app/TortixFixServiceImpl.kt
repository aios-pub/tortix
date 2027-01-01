package dev.tortix.app

import android.content.Context
import dev.tortix.app.util.Logger

/** Runs inside the Shizuku server process (shell uid), where the three
 *  phantom-process commands are permitted — the same identity adb would have. */
class TortixFixServiceImpl(private val context: Context) : TortixFixService.Stub() {

    private val commands = listOf(
        "device_config set_sync_disabled_for_tests persistent",
        "device_config put activity_manager max_phantom_process_count 2147483647",
        "settings put global settings_enable_monitor_phantom_procs false",
    )

    override fun applyFix(): String {
        val out = StringBuilder()
        for (cmd in commands) {
            val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            val rc = p.waitFor()
            out.append(text.trim()).append('\n')
            Logger.i("tortix-fix [$rc] $cmd")
        }
        return out.toString().trim().ifEmpty { "OK" }
    }

    override fun destroy() = Unit
}
