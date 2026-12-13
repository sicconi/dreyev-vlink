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
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** Foreground service that keeps the Bluetooth link and GPS running with the screen off. */
class ObdService : LifecycleService() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        createChannel()
        val types = if (Build.VERSION.SDK_INT >= 29)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            // A repeat start (reconnect after sleep) must keep the camera type it got on screen.
            val cam = if (cameraType && Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            ServiceCompat.startForeground(this, 1, notification("Connecting to adapter…"), types or cam)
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
                app.store.state.map { it.link.state to it.link.deviceName }.distinctUntilChanged(), app.clips.recording, app.vision.running,
            ) { link, rec, vis -> Triple(link, rec, vis) }.collect { (link, rec, vis) ->
                val (st, name) = link
                val text = when (st) {
                    LinkState.CONNECTED -> "Connected to ${name ?: "adapter"}"
                    LinkState.CONNECTING, LinkState.INITIALIZING -> "Connecting to ${name ?: "adapter"}…"
                    LinkState.ERROR -> "Reconnecting to ${name ?: "adapter"}…"
                    LinkState.DISCONNECTED -> "Disconnected"
                } + (if (rec) " · camera recording event clips" else "") + (if (vis && !rec) " · road camera on" else "")
                getSystemService(NotificationManager::class.java).notify(1, notification(text))
            }
        }
        // Event clips: the camera runs only while the setting is on and a drive is being logged.
        // Road camera (near misses): runs during a trip, whatever page is open, even in the background.
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(
                app.settings.map { listOf(it.eventClips, it.roadCamera, it.cabinCamera) }.distinctUntilChanged(), app.maneuvers.active, tripActive(app), app.visible, app.cameraGranted,
            ) { set, logging, trip, visible, _ -> set + listOf(logging, trip, visible) }
                .collect { l ->
                    val clipsOn = l[0]; val roadOn = l[1]; val cabinOn = l[2]; val logging = l[3]; val trip = l[4]; val visible = l[5]
                    val granted = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if ((clipsOn || roadOn || cabinOn) && granted && !cameraType) {
                        cameraType = if (visible) addCameraType() else false
                        if (!cameraType && !cameraTypeNoted && (logging || trip)) {
                            cameraTypeNoted = true
                            com.dreyev.vlink.data.AppLog.event("camera: trip started with the app in the background; road camera waits until the app is opened once")
                        }
                    }
                    // The ring buffer fills all trip long (READY or moving), not only once the drive log starts.
                    val rot = if (visible) displayRotation() else app.motion.mountRotation() ?: displayRotation()
                    // With the app in the background (phone locked) only a trip running now counts: the drive
                    // log stays open up to 10 min after the car stops, and the camera kept running with it
                    // (Roberto, Dec 2026). On screen, the open drive log keeps it on too, for testing.
                    val run = trip || (visible && logging)
                    if (clipsOn && granted && run && cameraType) app.clips.start(rot)
                    else app.clips.stop()
                    if (roadOn && granted && run && cameraType) {
                        app.vision.start(com.dreyev.vlink.data.LiveDetector.USER_TRIP, rot)
                    } else app.vision.stop(com.dreyev.vlink.data.LiveDetector.USER_TRIP)
                    // Cabin camera (driver attention): same rules, alongside the road camera.
                    if (cabinOn && granted && run && cameraType) app.driverCam.start(com.dreyev.vlink.data.DriverCam.USER_TRIP, rot)
                    else app.driverCam.stop(com.dreyev.vlink.data.DriverCam.USER_TRIP)
                }
        }
        return START_STICKY
    }

    private var wired = false
    private var baseTypes = 0
    private var cameraType = false
    private var cameraTypeNoted = false

    /**
     * A trip is on: the car is READY (engine running) or moving above 10 km/h. Goes off only
     * after [TRIP_OFF_MS] of neither, so a stop at a light or a short dropout doesn't restart the camera.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun tripActive(app: VLinkApp) = app.store.state.map { s ->
        val now = System.currentTimeMillis()
        val ready = s.engine?.takeIf { now - it.timeMs < 10_000 }?.value == com.dreyev.vlink.obd.EngineState.ON
        val speed = s.speedKmh?.takeIf { now - it.timeMs < 5_000 }?.value ?: s.gps?.takeIf { now - it.timeMs < 5_000 }?.value?.speedKmh
        ready || (speed ?: 0.0) >= 10.0
    }.distinctUntilChanged().transformLatest { on ->
        if (on) emit(true) else { kotlinx.coroutines.delay(TRIP_OFF_MS); emit(false) }
    }.onStart { emit(false) }.distinctUntilChanged()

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
        (application as VLinkApp).vision.stop(com.dreyev.vlink.data.LiveDetector.USER_TRIP)
        (application as VLinkApp).driverCam.stop(com.dreyev.vlink.data.DriverCam.USER_TRIP)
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

    companion object {
        const val CHANNEL = "obd_link"
        const val TRIP_OFF_MS = 60_000L
    }
}
