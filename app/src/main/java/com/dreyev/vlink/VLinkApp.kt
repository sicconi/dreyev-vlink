package com.dreyev.vlink

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.dreyev.vlink.bt.BleTransport
import com.dreyev.vlink.bt.DeviceScanner
import com.dreyev.vlink.bt.LinkKind
import com.dreyev.vlink.bt.SppTransport
import com.dreyev.vlink.data.AppSettings
import com.dreyev.vlink.data.ProfileRepository
import com.dreyev.vlink.data.SavedDevice
import com.dreyev.vlink.data.SettingsRepository
import com.dreyev.vlink.obd.CarIdentity
import com.dreyev.vlink.obd.ManufacturerProfile
import com.dreyev.vlink.obd.ObdConnection
import com.dreyev.vlink.obd.ObdTransport
import com.dreyev.vlink.obd.SimulatedElm327
import com.dreyev.vlink.obd.VehicleStore
import com.dreyev.vlink.sensors.MountCalibration
import com.dreyev.vlink.sensors.PhoneLocation
import com.dreyev.vlink.sensors.PhoneMotion
import com.dreyev.vlink.service.ObdService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * App-wide objects. The data layer lives here (not in an Activity) so it survives
 * rotation, keeps running in the foreground service, and can be shared with the
 * Android Auto car screen.
 */
class VLinkApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val store = VehicleStore()
    lateinit var settingsRepo: SettingsRepository; private set
    lateinit var settings: StateFlow<AppSettings>; private set
    lateinit var profiles: ProfileRepository; private set
    lateinit var efficiency: com.dreyev.vlink.data.EfficiencyMonitor; private set
    lateinit var scanner: DeviceScanner; private set
    lateinit var location: PhoneLocation; private set
    lateinit var motion: PhoneMotion; private set
    lateinit var trips: com.dreyev.vlink.data.TripRecorder; private set
    lateinit var maneuvers: com.dreyev.vlink.data.ManeuverLogger; private set
    /** Tones + spoken warnings (distracted, drowsy, average speed), each switchable. */
    val alerts by lazy { com.dreyev.vlink.data.AudioAlerts(this) }
    /** Section (average speed camera) check: Start / Stop by the driver. */
    lateinit var averageSpeed: com.dreyev.vlink.data.AverageSpeedMonitor; private set
    lateinit var speedLimits: com.dreyev.vlink.data.SpeedLimitMonitor; private set
    lateinit var clips: com.dreyev.vlink.data.ClipRecorder; private set
    lateinit var camera: com.dreyev.vlink.data.CameraHub; private set
    lateinit var vision: com.dreyev.vlink.data.LiveDetector; private set
    lateinit var driverCam: com.dreyev.vlink.data.DriverCam; private set
    /** Camera questions and "tell me when you see ..." watches (Hey Drive). */
    lateinit var sceneWatcher: com.dreyev.vlink.data.SceneWatcher; private set
    /** Is a trip on, and what to do with requested tasks when it ends. */
    lateinit var trip: com.dreyev.vlink.data.TripMonitor; private set
    /** The app is on screen (an activity is started). Android allows starting camera use in the background service only then. */
    val visible = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Camera permission, refreshed whenever the app comes to the front (a grant re-checks the camera users). */
    val cameraGranted = kotlinx.coroutines.flow.MutableStateFlow(false)
    lateinit var finder: com.dreyev.vlink.diag.SignalFinder; private set
    lateinit var tpms: com.dreyev.vlink.data.TpmsTracker; private set
    /** Voice assistant (Gemini); created on first use. */
    val assistant by lazy { com.dreyev.vlink.data.Assistant(this) }
    private lateinit var connection: ObdConnection
    private var simulated = false
    private var demoElectric = false

    override fun onCreate() {
        super.onCreate()
        com.dreyev.vlink.data.AppLog.install(this)
        com.dreyev.vlink.data.AppLog.event("app start, version ${BuildConfig.VERSION_NAME}")
        com.dreyev.vlink.data.AppLog.event("install: " + com.dreyev.vlink.data.MapDiagnostics.summary(this))
        settingsRepo = SettingsRepository(this)
        settings = settingsRepo.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())
        profiles = ProfileRepository(this)
        scanner = DeviceScanner(this)
        location = PhoneLocation(this, store)
        motion = PhoneMotion(this, store)
        motion.speedKmh = {
            // Fresh speed only (last 5 s): OBD first, then GPS. Lets the G sensor relearn "up" when stopped.
            val s = store.state.value
            val now = System.currentTimeMillis()
            s.speedKmh?.takeIf { now - it.timeMs < 5_000 }?.value
                ?: s.gps?.value?.takeIf { now - (s.gps?.timeMs ?: 0) < 5_000 }?.speedKmh
        }
        trips = com.dreyev.vlink.data.TripRecorder(this, store, scope)
        camera = com.dreyev.vlink.data.CameraHub(this)
        clips = com.dreyev.vlink.data.ClipRecorder(this, scope, camera)
        vision = com.dreyev.vlink.data.LiveDetector(this, camera)
        driverCam = com.dreyev.vlink.data.DriverCam(this, camera)
        driverCam.speedKmh = { motion.speedKmh() ?: 0.0 }
        maneuvers = com.dreyev.vlink.data.ManeuverLogger(this, store, motion, scope, vision, driverCam)
        speedLimits = com.dreyev.vlink.data.SpeedLimitMonitor(this, scope)
        averageSpeed = com.dreyev.vlink.data.AverageSpeedMonitor(this, scope)
        sceneWatcher = com.dreyev.vlink.data.SceneWatcher(this, scope)
        trip = com.dreyev.vlink.data.TripMonitor(this, scope)
        driverCam.monitor.onDriverEvent = { e -> maneuvers.reportDriver(e); alerts.driver(e) }
        driverCam.monitor.onStillClosed = { alerts.stillClosed() }
        maneuvers.onEvent = { e -> clips.request(e.startMs, e.startMs, e.endMs, e.type.name.lowercase().replace('_', '-')) }
        efficiency = com.dreyev.vlink.data.EfficiencyMonitor(this, store, scope)
        finder = com.dreyev.vlink.diag.SignalFinder(this)
        tpms = com.dreyev.vlink.data.TpmsTracker(this, store, scope)
        motion.onCalibrated = { c -> scope.launch { settingsRepo.setMountCalibration(c.encode()) } }
        // The adapter powers up with the car: when Bluetooth comes on or a device connects at the
        // radio level, try the saved adapter right away instead of waiting out the retry timer.
        // Also when the phone is unlocked or its screen comes on (often the moment a trip starts).
        // ACL_CONNECTED (the phone joining the car's Bluetooth) comes through CarLinkReceiver in the
        // manifest instead, so it also starts the app when Android has ended it.
        val btFilter = android.content.IntentFilter().apply {
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: Intent) {
                if (i.action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED &&
                    i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, 0) != android.bluetooth.BluetoothAdapter.STATE_ON) return
                linkTrigger(when (i.action) {
                    Intent.ACTION_SCREEN_ON -> "screen on"
                    Intent.ACTION_USER_PRESENT -> "phone unlocked"
                    else -> "Bluetooth on"
                })
            }
        }, btFilter, ContextCompat.RECEIVER_EXPORTED)
        // Driving (GPS) but no adapter yet: the adapter is surely awake by now, so don't let a
        // connection attempt that began while it slept hold things up. At most every 20 s.
        scope.launch {
            store.state.collect { st -> if (st.link.state == com.dreyev.vlink.obd.LinkState.CONNECTED && linkWake.isHeld) try { linkWake.release() } catch (_: Exception) {} }
        }
        scope.launch {
            var lastNudge = 0L
            store.state.collect { st ->
                val now = System.currentTimeMillis()
                val moving = st.gps?.takeIf { now - it.timeMs < 5_000 }?.value?.speedKmh?.let { it > 10 } == true
                if (moving && st.link.state != com.dreyev.vlink.obd.LinkState.CONNECTED && isConnectionRunning && now - lastNudge > 20_000) {
                    lastNudge = now
                    retryLink()
                }
            }
        }
        // Keep a copy of today's app log in Downloads/dreyev-vlink, next to the trip and maneuver
        // files, so everything can be found and sent from one folder.
        scope.launch {
            while (true) { kotlinx.coroutines.delay(30_000); checkSleep() }
        }
        // Camera pipeline timings, once a minute while a camera runs.
        scope.launch(Dispatchers.Default) {
            while (true) { kotlinx.coroutines.delay(60_000); com.dreyev.vlink.data.Perf.report(this@VLinkApp, 60_000)?.let { com.dreyev.vlink.data.AppLog.event(it) } }
        }
        scope.launch { visible.collect { if (it && asleep) wakeUp("app opened") } }
        scope.launch(Dispatchers.IO) {
            while (true) {
                kotlinx.coroutines.delay(LOG_COPY_MS)
                copyAppLog()
            }
        }
        scope.launch {
            settings.collect {
                motion.calibration = MountCalibration.decode(it.mountCalibration)
                driverCam.monitor.microsleepMs = (it.microsleepS * 1000).toLong()
            }
        }
        // Detector settings apply wherever the camera runs (Camera page or a trip in the background).
        scope.launch(Dispatchers.Main) {
            settings.collect { vision.setAccurate(it.visionAccurate); vision.setGpu(it.visionGpu); vision.setLanes(it.visionLanes) }
        }
        connection = ObdConnection(
            scope, store,
            profileFor = { car -> profiles.resolve(settings.value.profileId, car, simulated) },
            log = { Log.d("VLink", it); com.dreyev.vlink.data.AppLog.event("obd: $it") },
            trace = { Log.v("VLink", it) },
            fastMode = { settings.value.fastAdapter },
        )
    }

    fun copyAppLog() {
        com.dreyev.vlink.data.AppLog.latest(this)?.let { com.dreyev.vlink.data.Downloads.save(this, it, "text/plain") }
    }

    private companion object { const val LOG_COPY_MS = 120_000L; const val LINK_WAKE_MS = 180_000L; const val SLEEP_AFTER_MS = 10 * 60_000L; const val WAKE_TRY_MS = 3 * 60_000L }

    /** Start phone sensors (call once permissions are granted). */
    fun startPhoneSensors() {
        location.start()
        motion.start()
        maneuvers.start()
    }

    /** A new transport for [device], or null if Bluetooth can't find it. */
    fun transportFor(device: SavedDevice): (() -> ObdTransport)? {
        val bt = scanner.device(device.address) ?: return null
        return { if (device.kind == LinkKind.BLE) BleTransport(this, bt) else SppTransport(bt) }
    }

    val isSimulated get() = simulated

    /** Profile for the car currently connected (or last seen). */
    fun currentProfile(): ManufacturerProfile {
        val s = store.state.value
        return profiles.resolve(settings.value.profileId, CarIdentity(s.vin?.value, s.isEv), simulated)
    }

    /** Hand the adapter to the signal finder: stop live polling but keep the service running. */
    suspend fun pauseLink() {
        connection.stopAndRelease()
        kotlinx.coroutines.delay(800) // let the adapter drop the old Bluetooth link
    }

    /**
     * "Close app": drop the adapter link, stop GPS and motion sensors and the background
     * service. The activity then finishes itself.
     */
    fun shutdown() {
        com.dreyev.vlink.data.AppLog.event("close app")
        val copied = scope.launch(Dispatchers.IO) { copyAppLog() }
        efficiency.save()
        trip.closeAll("app closed")
        trips.stop()
        maneuvers.stop()
        connection.stop()
        simulated = false
        _demo.value = null
        location.stop()
        motion.stop()
        stopService(Intent(this, ObdService::class.java))
        // Android keeps the emptied process around, and with it anything it learned once at the
        // start (which cameras can run together; Google refusing the map). End it, so opening the
        // app again really starts it afresh. Only while nothing uses it: not if the driver
        // came back, not while the car screen is on.
        scope.launch(Dispatchers.IO) {
            copied.join()
            repeat(4) {
                kotlinx.coroutines.delay(5_000)   // files and settings finish writing
                val me = android.app.ActivityManager.RunningAppProcessInfo()
                android.app.ActivityManager.getMyMemoryState(me)
                if (me.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) return@launch
                if (me.importance >= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED) {
                    com.dreyev.vlink.data.AppLog.event("closed for good")
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
        }
    }

    /** Give the adapter back to the dashboard after the signal finder. */
    fun resumeLink() { if (simulated) startDemo(demoElectric) else autoConnect() }

    fun connect(device: SavedDevice) {
        val factory = transportFor(device) ?: return
        userDisconnected = false
        simulated = false
        _demo.value = null
        scope.launch { settingsRepo.setDevice(device) }
        connection.start(factory)
        try {
            ContextCompat.startForegroundService(this, Intent(this, ObdService::class.java))
        } catch (e: IllegalStateException) {
            // Android 12+ can refuse a foreground start from the background; the link still runs.
            Log.w("VLink", "foreground service not started", e)
        }
    }

    /** Try the adapter now: start the saved connection, or skip the wait before its next attempt. */
    private val linkWake by lazy {
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "vlink:adapter-link").apply { setReferenceCounted(false) }
    }

    /**
     * Keep the CPU awake for a few minutes while the adapter isn't connected yet: with the phone
     * locked in the car, sleep froze the retry timer, so whether the link came up by itself was
     * luck (Dec 2026). Released as soon as the adapter connects.
     */
    fun stayAwakeForLink() {
        try { linkWake.acquire(LINK_WAKE_MS) } catch (_: Exception) {}
    }

    /** Something suggests the car may be on ([why] goes to the app log): try the adapter now. */
    fun linkTrigger(why: String, carSign: Boolean = false) {
        if (store.state.value.link.state == com.dreyev.vlink.obd.LinkState.CONNECTED || simulated || userDisconnected) return
        // Asleep, the screen alone (a glance at a notification) isn't worth waking for: unlock is.
        if (asleep && why == "screen on") return
        com.dreyev.vlink.data.AppLog.event("obd: $why, trying the adapter now")
        if (asleep) wakeUp(why, short = !carSign)
        stayAwakeForLink()
        retryLink()
    }

    /**
     * Car off: after [SLEEP_AFTER_MS] with no adapter, no driving and the app not on screen, stop
     * everything that uses the battery (adapter retries, GPS, motion sensors, the service).
     * Roberto (Dec 2026): 1,245 tries in one night at home must not happen. Woken by the car's
     * Bluetooth connecting (CarLinkReceiver), the phone unlocking or its screen coming on,
     * Bluetooth turning on, Android Auto, or opening the app.
     */
    @Volatile var asleep = false; private set
    @Volatile private var lastActiveMs = System.currentTimeMillis()

    private fun checkSleep() {
        if (asleep || simulated || userDisconnected) return
        val now = System.currentTimeMillis()
        val st = store.state.value
        val moving = st.gps?.takeIf { now - it.timeMs < 10_000 }?.value?.speedKmh?.let { it > 10 } == true
        if (st.link.state == com.dreyev.vlink.obd.LinkState.CONNECTED || moving || visible.value) { lastActiveMs = now; return }
        if (now - lastActiveMs < SLEEP_AFTER_MS) return
        asleep = true
        com.dreyev.vlink.data.AppLog.event("sleep: no car for %d min, pausing adapter tries, GPS and sensors until the car's Bluetooth connects, the phone is unlocked or the app is opened".format(SLEEP_AFTER_MS / 60_000))
        connection.stop()
        location.stop()
        motion.stop()
        try { if (linkWake.isHeld) linkWake.release() } catch (_: Exception) {}
        // The service stays (idle, no camera: no trip): Android lets it use the camera in the
        // background only if it was started while the app was on screen, so keeping it means the
        // next trip, detected with the phone locked, gets its camera back.
    }

    /** Leave [asleep]. [short]: a hint only (unlock, screen on), so sleep again after [WAKE_TRY_MS]. */
    fun wakeUp(why: String, short: Boolean = false) {
        if (!asleep) { lastActiveMs = System.currentTimeMillis(); return }
        asleep = false
        lastActiveMs = System.currentTimeMillis() - if (short) SLEEP_AFTER_MS - WAKE_TRY_MS else 0
        com.dreyev.vlink.data.AppLog.event("sleep: awake ($why)")
        try { startPhoneSensors() } catch (e: Exception) { com.dreyev.vlink.data.AppLog.error("sleep: sensors", e) }
        autoConnect()
    }

    fun retryLink() {
        if (simulated || userDisconnected) return
        if (isConnectionRunning) { if (store.state.value.link.state != com.dreyev.vlink.obd.LinkState.CONNECTED) connection.retryNow() }
        else autoConnect()
    }

    /** Connect to the last used adapter, if any, unless a connection is already running. */
    fun autoConnect() {
        if (isConnectionRunning) return
        // Read the saved adapter from storage, not the in-memory copy: right after a fresh start (an app
        // update, a reboot) that copy is still the empty default for a moment, and the adapter was skipped.
        scope.launch(Dispatchers.Main) {
            val saved = settingsRepo.settings.first().device ?: return@launch
            if (!isConnectionRunning && !simulated && scanner.isEnabled) connect(saved)
        }
    }

    private val _demo = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)
    /** Running demo: false = gas car, true = EV, null = no demo (live adapter or nothing). */
    val demo: StateFlow<Boolean?> = _demo

    /** Demo mode without a car: [electric] answers like an EV, so the EV layout can be checked at home. */
    fun startDemo(electric: Boolean = false) {
        simulated = true
        demoElectric = electric
        _demo.value = electric
        connection.start({ SimulatedElm327(electric = electric) }, simulated = true)
    }

    /** End the demo and go back to the saved adapter (live mode), if there is one. */
    fun stopDemo() {
        if (!simulated) return
        simulated = false
        _demo.value = null
        connection.stop()
        autoConnect()
    }

    /** The person pressed Disconnect: don't reconnect on our own until they connect again. */
    private var userDisconnected = false

    fun disconnect() {
        userDisconnected = true
        _demo.value = null
        connection.stop()
        stopService(Intent(this, ObdService::class.java))
    }

    val isConnectionRunning get() = connection.isRunning
}
