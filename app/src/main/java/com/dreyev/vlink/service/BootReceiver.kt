package com.dreyev.vlink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.AppLog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Optional start at boot (Settings → Start when the phone starts). Reconnects to the saved
 * adapter in the background; the dashboard opens when you tap the app or Android Auto.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) { DrivingReceiver.register(context); return }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        // Android forgets driving-detection requests at reboot.
        DrivingReceiver.register(context)
        val app = context.applicationContext as VLinkApp
        val pending = goAsync()
        app.scope.launch {
            try {
                val s = app.settingsRepo.settings.first()
                AppLog.event("boot: start at boot = ${s.startAtBoot}")
                val device = s.device
                if (s.startAtBoot && device != null) app.connect(device)
            } catch (e: Exception) {
                AppLog.error("boot start", e)
            } finally {
                pending.finish()
            }
        }
    }
}
