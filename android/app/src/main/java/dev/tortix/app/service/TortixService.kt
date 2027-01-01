package dev.tortix.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dev.tortix.app.TortixApp
import dev.tortix.app.runtime.TortixRuntime
import dev.tortix.app.util.Logger

/**
 * Foreground service that keeps the userland alive while it is running. The real
 * work happens in [TortixRuntime]; this class only provides the foreground priority,
 * the notification and the optional wake lock.
 */
class TortixService : Service() {
    private lateinit var runtime: TortixRuntime
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        runtime = TortixRuntime.get(application as android.app.Application)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always called first: every entry into this service comes from
        // startForegroundService(), which demands a foreground notification.
        startForeground(NOTIFICATION_ID, TortixApp.notification(this))
        when (intent?.action) {
            ACTION_STOP -> stopLinux()
            else -> {
                if (!runtime.isRunning) runtime.start()
                updateWakeLock()
            }
        }
        return START_STICKY
    }

    private fun stopLinux() {
        runtime.stop()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        if (runtime.settings.keepAlive) {
            if (wakeLock?.isHeld != true) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tortix:runtime").apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_TIMEOUT_MS)
                }
                Logger.i("wake lock acquired")
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "tortix_runtime"
        const val ACTION_STOP = "dev.tortix.app.action.STOP"
        private const val NOTIFICATION_ID = 1
        // Longest value the system accepts without complaining; renewed on every start.
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 60 * 1000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TortixService::class.java))
        }

        fun stop(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TortixService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
