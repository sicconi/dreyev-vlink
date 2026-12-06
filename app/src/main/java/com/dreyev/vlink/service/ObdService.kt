package com.dreyev.vlink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.dreyev.vlink.MainActivity
import com.dreyev.vlink.R
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.LinkState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Foreground service that keeps the Bluetooth link and GPS running with the screen off. */
class ObdService : LifecycleService() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        createChannel()
        val types = if (Build.VERSION.SDK_INT >= 29)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            ServiceCompat.startForeground(this, 1, notification("Connecting to adapter…"), types)
            baseTypes = types
        } catch (e: Exception) {
            // Location permission missing → run as connected-device only. If Android refuses
            // that too (e.g. started from Android Auto in the background), keep the app alive
            // without the notification; the link itself runs in the app process.
            com.dreyev.vlink.data.AppLog.error("foreground start with location refused", e)
            try {
                if (Build.VERSION.SDK_INT >= 29) ServiceCompat.startForeground(this, 1, notification("Connecting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                baseTypes = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            } catch (e2: Exception) {
                com.dreyev.vlink.data.AppLog.error("foreground start refused", e2)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val app = application as VLinkApp
        if (wired) return START_STICKY
        wired = true
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(
                app.store.state.map { it.link.state to it.link.deviceName }.distinctUntilChanged(), app.clips.recording,
            ) { link, rec -> link to rec }.collect { (link, rec) ->
                val (st, name) = link
                val text = when (st) {
                    LinkState.CONNECTED -> "Connected to ${name ?: "adapter"}"
                    LinkState.CONNECTING, LinkState.INITIALIZING -> "Connecting to ${name ?: "adapter"}…"
                    LinkState.ERROR -> "Reconnecting to ${name ?: "adapter"}…"
                    LinkState.DISCONNECTED -> "Disconnected"
                } + if (rec) " · camera recording event clips" else ""
                getSystemService(NotificationManager::class.java).notify(1, notification(text))
            }
        }
        // Event clips: the camera runs only while the setting is on and a drive is being logged.
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(app.settings.map { it.eventClips }.distinctUntilChanged(), app.maneuvers.active) { on, active -> on to active }
                .collect { (on, active) ->
                    val granted = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (on && granted && !cameraType) cameraType = addCameraType()
                    if (on && granted && active && cameraType) app.clips.start(this@ObdService, displayRotation())
                    else app.clips.stop()
                }
        }
        return START_STICKY
    }

    private var wired = false
    private var baseTypes = 0
    private var cameraType = false

    /**
     * Android lets a service use the camera in the background only if it declared that while the
     * app was on screen. Android Auto or a reboot can start the service in the background: then
     * this fails and clips stay off until the app is opened.
     */
    private fun addCameraType(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return true
        return try {
            ServiceCompat.startForeground(this, 1, notification("Connecting…"), baseTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            true
        } catch (e: Exception) {
            com.dreyev.vlink.data.AppLog.error("clips: camera not allowed for the background service (open the app to enable)", e)
            false
        }
    }

    private fun displayRotation(): Int =
        getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0

    override fun onDestroy() {
        (application as VLinkApp).clips.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Vehicle connection", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("dreyev VLink")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object { const val CHANNEL = "obd_link" }
}
