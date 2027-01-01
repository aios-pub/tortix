package dev.tortix.app

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.tortix.app.runtime.TortixRuntime
import dev.tortix.app.runtime.Settings
import dev.tortix.app.ui.TortixTheme
import dev.tortix.app.ui.MainScreen

/**
 * Control panel: status, image installation, settings and logs.
 *
 * Extras for scripting a device (adb shell am start ...):
 *   --es image_path <path>   import this image file instead of using the file picker
 *   --es session <mode>      session mode: desktop | web | none
 */
open class MainActivity : ComponentActivity() {
    /** The home-screen entry starts Linux and shows the desktop right away. */
    protected open val autoStart: Boolean = false

    /** Image path pending import; set from either onCreate or onNewIntent. */
    private val importRequest = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            TortixTheme {
                val pending by importRequest
                MainScreen(autoStart = autoStart, importPath = pending)
            }
        }
    }

    // Also handle relaunch intents while the activity is already on top:
    // `am start` on a running activity delivers extras here, not to onCreate.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_SESSION)?.let { mode ->
            if (mode in Settings.MODES) TortixRuntime.get(applicationContext as Application).settings.sessionMode = mode
        }
        intent?.getStringExtra(EXTRA_IMAGE_PATH)?.let { importRequest.value = it }
    }

    companion object {
        private const val EXTRA_IMAGE_PATH = "image_path"
        private const val EXTRA_SESSION = "session"
    }
}

/** Shown when tortix is chosen as the default home screen. */
class HomeActivity : MainActivity() {
    override val autoStart: Boolean = true
}
