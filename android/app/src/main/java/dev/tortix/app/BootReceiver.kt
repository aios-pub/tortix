package dev.tortix.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.tortix.app.runtime.TortixRuntime
import dev.tortix.app.service.TortixService

/** Starts Linux after boot when the user asked for it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val runtime = TortixRuntime.get(context.applicationContext as android.app.Application)
        if (!runtime.settings.autostart) return
        val pending = goAsync()
        Thread {
            try {
                TortixService.start(context)
                if (runtime.settings.openDesktopOnStart) {
                    context.startActivity(
                        Intent(context, HomeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}
