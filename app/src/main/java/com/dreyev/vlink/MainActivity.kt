package com.dreyev.vlink

import android.Manifest
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import com.dreyev.vlink.obd.LinkState
import com.dreyev.vlink.ui.BottomTabs
import com.dreyev.vlink.ui.C
import com.dreyev.vlink.ui.DriveLandscape
import com.dreyev.vlink.ui.DriveScreen
import com.dreyev.vlink.ui.EnginePill
import com.dreyev.vlink.ui.LandscapeStatus
import com.dreyev.vlink.ui.LogoChip
import com.dreyev.vlink.ui.FitToHeight
import com.dreyev.vlink.ui.DynamicsScreen
import com.dreyev.vlink.ui.ManeuverLogState
import com.dreyev.vlink.ui.DynamicsLandscape
import com.dreyev.vlink.ui.MapScreen
import com.dreyev.vlink.ui.RecordButton
import com.dreyev.vlink.ui.ScreenHeader
import com.dreyev.vlink.ui.SettingsButton
import com.dreyev.vlink.ui.SettingsScreen
import com.dreyev.vlink.ui.Tab
import com.dreyev.vlink.ui.TiresLandscape
import com.dreyev.vlink.ui.TiresScreen
import com.dreyev.vlink.ui.TopTabs
import com.dreyev.vlink.ui.VLinkTheme
import com.dreyev.vlink.ui.VehicleScreen
import com.dreyev.vlink.ui.VehicleLandscape
import com.dreyev.vlink.ui.LinkIcon
import com.dreyev.vlink.ui.LandscapeDashboard
import com.dreyev.vlink.ui.linkSubtitle
import com.dreyev.vlink.ui.linkTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Last time the person touched the screen (keeps it on for a while with the car off). */
    @Volatile private var lastTouchMs = System.currentTimeMillis()
    override fun onUserInteraction() { super.onUserInteraction(); lastTouchMs = System.currentTimeMillis() }
    private companion object { const val IDLE_KEEP_ON_MS = 120_000L }

    private val app get() = application as VLinkApp

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        app.startPhoneSensors()
        com.dreyev.vlink.service.DrivingReceiver.register(this)
        app.scanner.refreshBonded()
        app.autoConnect()
        permissionAnswers.value++
    }
    private val permissionAnswers = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val neededPermissions by lazy {
        buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_SCAN) }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (Build.VERSION.SDK_INT <= 28) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
    /** Android's prompts were shown (or weren't needed) since this activity started. */
    private var permissionsAsked = false
    private fun askPermissions() { permissionsAsked = true; permissions.launch(neededPermissions.toTypedArray()) }
    private fun permissionsMissing() = neededPermissions.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }

    private val updateResult = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode != RESULT_OK) com.dreyev.vlink.data.AppLog.event("update: not finished (result ${r.resultCode})")
    }
    private val updater by lazy { com.dreyev.vlink.data.AppUpdater(this, updateResult) }

    override fun onStart() {
        super.onStart()
        app.visible.value = true
    }

    override fun onStop() {
        app.visible.value = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        app.cameraGranted.value = checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // Opening the app at the start of a trip: don't wait for the retry timer.
        app.retryLink()
        updater.resumeIfRunning()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A new install explains the permissions in the tour first and asks from there. Everyone else
        // (tour done, an adapter saved, or all granted) goes straight on.
        lifecycleScope.launch {
            val st = app.settingsRepo.settings.first()
            if (st.tourSeen || st.device != null || !permissionsMissing()) askPermissions()
        }
        if (savedInstanceState == null) updater.check()

        setContent {
            val settings by app.settings.collectAsState()
            VLinkTheme(settings.theme) {
                var opening by rememberSaveable { mutableStateOf(com.dreyev.vlink.ui.Opening.LOADING) }
                var showSettings by rememberSaveable { mutableStateOf(false) }
                val touring = opening == com.dreyev.vlink.ui.Opening.TOUR // always light
                val dark = C.isDark && !touring
                LaunchedEffect(dark) {
                    // Dark status/nav bar icons on the light theme, light icons on the dark one.
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                // Keep the screen on only while the car is READY (engine running): once it is switched
                // off, the phone dims and locks on its own timeout again.
                val carOn by androidx.compose.runtime.produceState(false) {
                    while (true) {
                        val e = app.store.state.value.engine
                        value = e != null && e.value == com.dreyev.vlink.obd.EngineState.ON && System.currentTimeMillis() - e.timeMs < 10_000
                        kotlinx.coroutines.delay(2_000)
                    }
                }
                // With the car off, stay on for 2 minutes after the last touch, then the phone's own timeout applies.
                val recentTouch by androidx.compose.runtime.produceState(true) {
                    while (true) { value = System.currentTimeMillis() - lastTouchMs < IDLE_KEEP_ON_MS; kotlinx.coroutines.delay(2_000) }
                }
                val update by updater.offer.collectAsState()
                update?.let {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { updater.later() },
                        title = { androidx.compose.material3.Text("Update available") },
                        text = { androidx.compose.material3.Text("A newer version of dreyev VLink is on Google Play. Update now? The app restarts when it's done.") },
                        confirmButton = { androidx.compose.material3.TextButton(onClick = { updater.start() }) { androidx.compose.material3.Text("Update now") } },
                        dismissButton = { androidx.compose.material3.TextButton(onClick = { updater.later() }) { androidx.compose.material3.Text("Later") } },
                    )
                }
                LaunchedEffect(settings.keepScreenOn, carOn, recentTouch) {
                    if (settings.keepScreenOn && (carOn || recentTouch)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                val help = remember { com.dreyev.vlink.ui.HelpActions({ opening = com.dreyev.vlink.ui.Opening.GUIDE }, { opening = com.dreyev.vlink.ui.Opening.TOUR }) }
                // "Hey Drive, show the tires" while the logo dial or the guide is up: go there.
                LaunchedEffect(Unit) { app.assistant.pageRequests.collect { if (opening != com.dreyev.vlink.ui.Opening.TOUR) opening = com.dreyev.vlink.ui.Opening.NONE } }
                Box(Modifier.fillMaxSize().background(if (touring) com.dreyev.vlink.ui.TourBackground else C.bg).safeDrawingPadding()) {
                    androidx.compose.runtime.CompositionLocalProvider(com.dreyev.vlink.ui.LocalHelp provides help) {
                        AssistantHost(app) {
                            // Under the opening pages the dashboard already runs, but screen readers skip it.
                            val covered = opening != com.dreyev.vlink.ui.Opening.NONE
                            Box(if (covered) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) { Dashboard(app, showSettings) { showSettings = it } }
                            com.dreyev.vlink.ui.OpeningPages(
                                app, opening, { opening = it }, { !permissionsAsked && permissionsMissing() }, ::askPermissions, permissionAnswers,
                            ) { showSettings = true }
                        }
                    }
                }
            }
        }
    }

}

/** Tires page line: the latest sensor change in the last 30 days, else "unchanged since". */
private fun tpmsNote(i: com.dreyev.vlink.data.TpmsTracker.Info): com.dreyev.vlink.ui.TpmsNoteData? {
    if (i.ids.size < 4) return null
    val fmt = java.text.SimpleDateFormat("MMM d", java.util.Locale.US)
    val last = i.events.lastOrNull()
    return if (last != null && System.currentTimeMillis() - last.timeMs < 30L * 86_400_000L)
        com.dreyev.vlink.ui.TpmsNoteData("${fmt.format(java.util.Date(last.timeMs))}: ${last.text}.", true)
    else com.dreyev.vlink.ui.TpmsNoteData("Same sensors at each wheel since ${fmt.format(java.util.Date(i.sinceMs))}.", false)
}

/** Puts the assistant's mic in the page headers and its answers over the page. */
@Composable
private fun AssistantHost(app: VLinkApp, content: @Composable () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val a = app.assistant
    val state by a.state.collectAsState()
    val mic = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) a.toggle() else android.widget.Toast.makeText(ctx, "The assistant needs the microphone.", android.widget.Toast.LENGTH_LONG).show() }
    val onMic = {
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) a.toggle()
        else mic.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    // "Hey Drive": only while the app is on screen and the car is on (READY), and the assistant is idle.
    val speaking by a.speaking.collectAsState()
    val appSettings by app.settings.collectAsState()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val started by lifecycle.currentStateFlow.collectAsState()
    val carOn by androidx.compose.runtime.produceState(false) {
        while (true) {
            val e = app.store.state.value.engine
            value = e != null && e.value == com.dreyev.vlink.obd.EngineState.ON && System.currentTimeMillis() - e.timeMs < 10_000
            kotlinx.coroutines.delay(2_000)
        }
    }
    val wakeAllowed = (carOn || appSettings.wakeWordAlways) && started.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val wakeHold by a.wakeHold.collectAsState()
    LaunchedEffect(wakeAllowed, state, speaking, appSettings.wakeWord, appSettings.wakeQuiet, wakeHold) { a.updateWake(wakeAllowed) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { a.updateWake(false) } }
    val wakeOn by a.wakeOn.collectAsState()
    val tpms by app.tpms.info.collectAsState()
    val tpmsNote = remember(tpms) { tpmsNote(tpms) }
    androidx.compose.runtime.CompositionLocalProvider(
        com.dreyev.vlink.ui.LocalAssistantButton provides { com.dreyev.vlink.ui.MicButton(state, wakeOn, onMic) },
        com.dreyev.vlink.ui.LocalTpmsNote provides tpmsNote,
        com.dreyev.vlink.ui.LocalDriveExtra provides { com.dreyev.vlink.ui.AverageSpeedFor(app, Modifier.fillMaxWidth()) },
    ) {
        Box(Modifier.fillMaxSize()) {
            content()
            com.dreyev.vlink.ui.WatchBanner(app, Modifier.align(Alignment.TopCenter).padding(top = 60.dp))
            com.dreyev.vlink.ui.TripEndQuestion(app)
            com.dreyev.vlink.ui.AssistantPanel(state, { a.dismiss() }, { q -> a.ask(q) })
        }
    }
}

@Composable
private fun Dashboard(app: VLinkApp, showSettings: Boolean, setShowSettings: (Boolean) -> Unit) {
    val s by app.store.state.collectAsState()
    val settings by app.settings.collectAsState()
    val recording by app.trips.recordingFile.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.DRIVE) }
    LaunchedEffect(Unit) { app.assistant.pageRequests.collect { setShowSettings(false); tab = it } }
    LaunchedEffect(tab, showSettings) { app.assistant.page = tab }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }
    val u = settings.units
    val mapScope = androidx.compose.runtime.rememberCoroutineScope()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val tablet = com.dreyev.vlink.ui.isTabletWindow()

    if (showSettings) {
        BackHandler { setShowSettings(false) }
        SettingsScreen(app) { setShowSettings(false) }
        return
    }
    val (title, dot) = linkTitle(s)
    val trail = app.location.trail.toList()
    val rough by app.location.rough.collectAsState()
    val clipsNow by app.clips.clips.collectAsState()

    if (landscape) {
        val logging by app.maneuvers.active.collectAsState()
        val marks by app.maneuvers.marks.collectAsState()
        val review by app.maneuvers.review.collectAsState()
        val live by app.maneuvers.live.collectAsState()
        LandscapeDashboard(
            s, u, tab, { tab = it }, trail, now,
            settings.mapSatellite, { v -> mapScope.launch { app.settingsRepo.setMapSatellite(v) } }, { app.location.clearTrail() },
            { app.efficiency.resetTrip() }, { app.efficiency.resetLongTerm() }, { setShowSettings(true) },
            maneuverLog = ManeuverLogState(logging, marks, { app.maneuvers.mark() }, review, app.maneuvers::objectTo, app.maneuvers::undoObjection, app.maneuvers.tuning, clipsNow),
            liveEvent = live,
            mapPins = com.dreyev.vlink.ui.maneuverPins(review, u),
            onRejectLive = { app.maneuvers.rejectLive(it) },
            camera = { com.dreyev.vlink.ui.CameraPage(app) },
            tablet = tablet, rough = rough,
        )
    } else {
        Column(Modifier.fillMaxSize()) {
            when (tab) {
                Tab.DRIVE -> ScreenHeader(title, linkSubtitle(s), dot, { setShowSettings(true) }) { EnginePill(s) }
                Tab.DYNAMICS -> ScreenHeader("Dynamics", linkSubtitle(s), dot, { setShowSettings(true) }) { EnginePill(s) }
                Tab.TIRES -> ScreenHeader("Tires", if (s.link.state == LinkState.CONNECTED) "TPMS via ${s.profileName ?: "manufacturer PIDs"}" else linkSubtitle(s), dot, { setShowSettings(true) }) { EnginePill(s) }
                Tab.VEHICLE -> ScreenHeader(
                    "Vehicle & GPS",
                    listOfNotNull(s.link.protocol, s.batteryV?.value?.let { "%.1f V".format(it) }, if (s.link.simulated) "simulated" else null).joinToString(" · ").ifEmpty { linkSubtitle(s) },
                    dot, { setShowSettings(true) },
                ) { RecordButton(recording != null) { app.trips.toggle() } }
                Tab.CAMERA -> ScreenHeader("Camera", "Vehicles ahead · on-phone detection", dot, { setShowSettings(true) }) { EnginePill(s) }
                Tab.MAP -> ScreenHeader("Map", s.gps?.value?.let { "GPS ±${it.accuracyM?.toInt() ?: "?"} m · ${it.satellites ?: "?"} sats" } ?: "Waiting for GPS fix", dot, { setShowSettings(true) }) { EnginePill(s) }
            }
            val livePortrait by app.maneuvers.live.collectAsState()
            val reviewPortrait by app.maneuvers.review.collectAsState()
            var pickedPin by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Long?>(null) }
            Box(Modifier.fillMaxWidth().weight(1f)) {
            if (tab == Tab.CAMERA) com.dreyev.vlink.ui.CameraPage(app)
            else if (tab == Tab.MAP) Box(Modifier.fillMaxSize()) { MapScreen(
                    s, u, trail, settings.mapSatellite, { v -> mapScope.launch { app.settingsRepo.setMapSatellite(v) } },
                    com.dreyev.vlink.ui.maneuverPins(reviewPortrait, u, withRejected = true), { id -> pickedPin = id }, rough,
                ) { app.location.clearTrail() }
                reviewPortrait.firstOrNull { it.id == pickedPin }?.let { r ->
                    com.dreyev.vlink.ui.ManeuverDetailsDialog(r, u, app.maneuvers.tuning, app.maneuvers::objectTo, app.maneuvers::undoObjection, clipsNow[r.id]) { pickedPin = null }
                } }
            else if (tablet) {
                val logging by app.maneuvers.active.collectAsState()
                val marks by app.maneuvers.marks.collectAsState()
                com.dreyev.vlink.ui.TabletPortraitPage(
                    tab, s, u, now, { app.efficiency.resetTrip() }, { app.efficiency.resetLongTerm() },
                    ManeuverLogState(logging, marks, { app.maneuvers.mark() }, reviewPortrait, app.maneuvers::objectTo, app.maneuvers::undoObjection, app.maneuvers.tuning, clipsNow),
                )
            }
            else FitToHeight(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    when (tab) {
                        Tab.DRIVE -> DriveScreen(s, u, now, { app.efficiency.resetTrip() }, { app.efficiency.resetLongTerm() })
                        Tab.DYNAMICS -> {
                            val logging by app.maneuvers.active.collectAsState()
                            val marks by app.maneuvers.marks.collectAsState()
                            val review by app.maneuvers.review.collectAsState()
                            DynamicsScreen(s, u, ManeuverLogState(logging, marks, { app.maneuvers.mark() }, review, app.maneuvers::objectTo, app.maneuvers::undoObjection, app.maneuvers.tuning, clipsNow))
                        }
                        Tab.TIRES -> TiresScreen(s, u, now)
                        Tab.VEHICLE -> VehicleScreen(s, u, trail, { app.efficiency.resetTrip() }, { app.efficiency.resetLongTerm() })
                        Tab.MAP, Tab.CAMERA -> Unit
                    }
                }
            }
            livePortrait?.let { com.dreyev.vlink.ui.ManeuverChip(it, Modifier.align(Alignment.TopCenter).padding(top = 4.dp)) { app.maneuvers.rejectLive(it) } }
            }
            BottomTabs(Tab.entries, tab) { tab = it }
        }
    }
}
