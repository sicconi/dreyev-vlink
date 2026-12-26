package com.dreyev.vlink.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.data.Edition
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.bt.AdapterDevice
import com.dreyev.vlink.bt.LinkKind
import com.dreyev.vlink.data.SavedDevice
import com.dreyev.vlink.obd.LinkState
import com.dreyev.vlink.obd.TempUnit
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.UnitSystem
import com.dreyev.vlink.sensors.CalStep
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(app: VLinkApp, onBack: () -> Unit) {
    val settings by app.settings.collectAsState()
    val state by app.store.state.collectAsState()
    val devices by app.scanner.devices.collectAsState()
    val scanning by app.scanner.scanning.collectAsState()
    val cal by app.motion.calStep.collectAsState()
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val u = settings.units
    var importMsg by remember { mutableStateOf<String?>(null) }
    val profiles = remember(importMsg) { app.profiles.all() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importMsg = app.profiles.import(uri).fold({ "Imported “${it.name}”" }, { "Could not import: ${it.message}" })
    }

    var showFinder by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var showVoice by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        app.scanner.refreshBonded()
        onDispose { app.scanner.stopBleScan() }
    }
    if (showFinder) {
        SignalFinderScreen(app) { showFinder = false }
        return
    }
    if (showLicenses) {
        LicensesScreen { showLicenses = false }
        return
    }
    if (showVoice) {
        VoiceSamplesScreen(app) { showVoice = false }
        return
    }

    Column(Modifier.fillMaxSize().background(C.bg)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Text("‹", color = C.text, fontSize = 26.sp) }
            Text("Settings", color = C.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {

            // ---- Guide ----
            LocalHelp.current?.let { help ->
                DashCard(Modifier.fillMaxWidth()) {
                    SectionLabel("Help")
                    Text("What the app does, what is on each page and what you can say. Also opens when you tap the dreyev logo.", color = C.textFaint, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton("Open the guide", C.obd, onClick = help.openGuide)
                        ActionButton("Replay the tour", C.textDim, onClick = help.replayTour)
                    }
                    PrivacyLink()
                }
            }

            // ---- Adapter ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("OBD-II adapter")
                val (title, dot) = linkTitle(state)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusDot(dot); Text(title, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    listOfNotNull(state.link.deviceName, state.link.protocol, state.batteryV?.value?.let { "%.1f V".format(it) }, state.link.message).joinToString(" · ").ifEmpty { "Pair your VLink in Android Bluetooth settings first (PIN 1234 or 0000), then pick it below." },
                    color = C.textFaint, fontSize = 11.sp,
                )
                if (state.link.state != LinkState.DISCONNECTED) {
                    ActionButton("Disconnect", C.red) { app.disconnect() }
                }
                if (!app.scanner.isAvailable) Text("This phone has no Bluetooth.", color = C.red, fontSize = 12.sp)
                else if (!app.scanner.isEnabled) Text("Bluetooth is off. Turn it on to see your adapter.", color = C.mfr, fontSize = 12.sp)
                // Above the (often long) list of paired devices, so demo and live mode are one tap apart.
                ActionButton(if (scanning) "Stop BLE scan" else "Scan for BLE adapters", C.obd) {
                    if (scanning) app.scanner.stopBleScan() else app.scanner.startBleScan()
                }
                // Demo mode without a car, as a gas car or as an EV (to check the EV layout at home).
                // The running demo's button is filled; tap it again to stop and return to the adapter.
                val demo by app.demo.collectAsState()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(if (demo == false) "Stop demo: gas car" else "Demo: gas car", C.phone, filled = demo == false) {
                        if (demo == false) app.stopDemo() else { app.startDemo(electric = false); onBack() }
                    }
                    ActionButton(if (demo == true) "Stop demo: EV" else "Demo: EV", C.phone, filled = demo == true) {
                        if (demo == true) app.stopDemo() else { app.startDemo(electric = true); onBack() }
                    }
                }
                if (demo != null) Text(
                    if (settings.device != null) "Demo running. Stop it to reconnect to ${settings.device?.name}." else "Demo running. Stop it, then pick your adapter below.",
                    color = C.phone, fontSize = 12.sp,
                )
                devices.forEach { d -> DeviceRow(d, settings.device?.address == d.address) { app.connect(SavedDevice(d.address, d.name, d.kind)) } }
            }

            // ---- Appearance ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Appearance")
                Text("Theme", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("System follows your phone's dark mode setting. Saved across restarts.", color = C.textFaint, fontSize = 11.sp)
                val modes = ThemeMode.entries
                Segmented(modes.map { m -> (when (m) { ThemeMode.SYSTEM -> "System"; ThemeMode.DARK -> "Dark"; ThemeMode.LIGHT -> "Light" }) to (settings.theme == m) }) { i ->
                    scope.launch { app.settingsRepo.setTheme(modes[i]) }
                }
            }

            // ---- Units ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Units")
                Text("Measurement system", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("Speed, distance, pressure and acceleration", color = C.textFaint, fontSize = 11.sp)
                Segmented(listOf("Imperial (US)" to (u.system == UnitSystem.IMPERIAL), "Metric" to (u.system == UnitSystem.METRIC))) { i ->
                    scope.launch { app.settingsRepo.setUnitSystem(if (i == 0) UnitSystem.IMPERIAL else UnitSystem.METRIC) }
                }
                Text("Temperature", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                Text("Outside air and tire temperatures", color = C.textFaint, fontSize = 11.sp)
                Segmented(listOf("Fahrenheit (°F)" to (u.temp == TempUnit.F), "Celsius (°C)" to (u.temp == TempUnit.C))) { i ->
                    scope.launch { app.settingsRepo.setTempUnit(if (i == 0) TempUnit.F else TempUnit.C) }
                }
                SectionLabel("Preview", Modifier.padding(top = 6.dp))
                previewRows(u).forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(k, color = C.textMuted, fontSize = 12.sp); Text(v, color = C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text("Saved on this phone and restored every time the app starts. First launch uses Imperial and °F.", color = C.textFaint, fontSize = 11.sp)
                ActionButton("Reset to US defaults", C.textDim) { scope.launch { app.settingsRepo.resetUnits() } }
            }

            // ---- Manufacturer profile ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Manufacturer profile (MFR signals)")
                Text(
                    "Brake, steering, wheel speeds, TPMS, turn signals, seatbelts and car acceleration need manufacturer PIDs. Auto picks a profile by VIN; any electric car without a match uses the Ioniq 5 profile and EV screens, and petrol/diesel cars use standard OBD-II.",
                    color = C.textFaint, fontSize = 11.sp,
                )
                ChoiceRow("Auto (VIN, then EV → Ioniq 5)", settings.profileId == "auto") { scope.launch { app.settingsRepo.setProfile("auto") } }
                profiles.forEach { p ->
                    ChoiceRow(p.name, settings.profileId == p.id, p.notes) { scope.launch { app.settingsRepo.setProfile(p.id) } }
                }
                ActionButton("Import profile (.json)", C.mfr) { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }
                importMsg?.let { Text(it, color = C.textDim, fontSize = 11.sp) }
                Text("Active now: ${state.profileName ?: "none"}. Changes apply on the next connection.", color = C.textFaint, fontSize = 11.sp)
            }

            // ---- Signal finder ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Signal finder (experimental)")
                Text(
                    "Shows why a gauge reads N/A, scans your car for more data, and logs it while you use the turn signals, belts and brake. Share the log so new signals can be added.",
                    color = C.textFaint, fontSize = 11.sp,
                )
                ActionButton("Open signal finder", C.mfr) { showFinder = true }
            }

            // ---- Phone mount ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Phone mount calibration")
                Text(
                    when (cal) {
                        CalStep.IDLE -> if (settings.mountCalibration != null) "Calibrated. Recalibrate if you move the mount." else "Not calibrated: assumes the screen faces you. Calibrate for best phone G-force readings."
                        CalStep.HOLD_STILL -> "Step 1 of 2: keep the car still…"
                        CalStep.BRAKE_GENTLY -> "Step 2 of 2: drive straight and brake gently to a stop."
                        CalStep.DONE -> "Done. Phone acceleration now uses vehicle axes."
                        CalStep.FAILED -> "Didn't detect a stop within 20 s. Try again."
                    },
                    color = C.textDim, fontSize = 12.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Calibrate", C.phone) { app.motion.beginCalibration() }
                    if (settings.mountCalibration != null) ActionButton("Clear", C.textDim) {
                        app.motion.calibration = null; scope.launch { app.settingsRepo.setMountCalibration(null) }
                    }
                }
            }

            DashCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Keep screen on", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("While the dashboard is open and the car is READY", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.keepScreenOn, { v -> scope.launch { app.settingsRepo.setKeepScreenOn(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
            }
            // ---- Road camera during trips (near misses) ----
            run {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                    if (ok) scope.launch { app.settingsRepo.setRoadCamera(true) }
                }
                val running by app.vision.running.collectAsState()
                val granted = ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                DashCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Road camera during trips", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "While the car is on, the rear camera watches the road on every page, even with the screen off, and stops when the trip ends. It catches near misses " +
                                    "(hard braking or swerving with a very short time to collision), close calls and lane changes into tight gaps. " +
                                    "Everything stays on the phone. Android allows this only if the app was opened once during the trip. Uses more battery and warms the phone." +
                                    (if (settings.roadCamera && !granted) " Needs camera access." else "") + (if (running) " Running now." else ""),
                                color = C.textFaint, fontSize = 11.sp,
                            )
                        }
                        Switch(settings.roadCamera && granted, { v ->
                            if (v && !granted) askCamera.launch(android.Manifest.permission.CAMERA)
                            else scope.launch { app.settingsRepo.setRoadCamera(v) }
                        }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                    }
                }
            }
            // ---- Cabin camera (driver attention) ----
            run {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                    if (ok) scope.launch { app.settingsRepo.setCabinCamera(true) }
                }
                val running by app.driverCam.running.collectAsState()
                val note by app.driverCam.note.collectAsState()
                val granted = ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                DashCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Cabin camera: driver attention (test)", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "The front camera watches the driver's face during trips and on the Camera page: eyes on the road, long looks away, " +
                                    "eyes closing (drowsiness). Each near miss notes where the driver was looking just before. Runs on the phone; no video is saved or sent. " +
                                    "Needs a phone that can run both cameras at once and a lit face (no night vision)." +
                                    (if (settings.cabinCamera && !granted) " Needs camera access." else "") + (note?.let { " $it." } ?: if (running) " Running now." else ""),
                                color = C.textFaint, fontSize = 11.sp,
                            )
                        }
                        Switch(settings.cabinCamera && granted, { v ->
                            if (v && !granted) askCamera.launch(android.Manifest.permission.CAMERA)
                            else scope.launch { app.settingsRepo.setCabinCamera(v) }
                        }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                    }
                    // Microsleep length: 1-4 s in half seconds.
                    var sleepS by androidx.compose.runtime.remember(settings.microsleepS) { androidx.compose.runtime.mutableFloatStateOf(settings.microsleepS.toFloat()) }
                    androidx.compose.foundation.layout.Spacer(Modifier.height(10.dp))
                    Text(
                        "Microsleep: eyes closed for %.1f s or more".format(java.util.Locale.US, sleepS),
                        color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    )
                    androidx.compose.material3.Slider(
                        value = sleepS,
                        onValueChange = { sleepS = (Math.round(it * 2) / 2f).coerceIn(1f, 4f) },
                        onValueChangeFinished = { scope.launch { app.settingsRepo.setMicrosleepS(sleepS.toDouble()) } },
                        valueRange = 1f..4f, steps = 5,
                        colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = C.obd, activeTrackColor = C.obd),
                    )
                    Text("Shorter catches more, but long blinks may count too. 0.5 s is the textbook value.", color = C.textFaint, fontSize = 11.sp)
                }
            }
            // ---- Battery optimization (background connection) ----
            run {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                var free by androidx.compose.runtime.remember { mutableStateOf(pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true) }
                val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
                androidx.compose.runtime.DisposableEffect(owner) {
                    val o = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) free = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true }
                    owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
                }
                DashCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (free) "Battery: unrestricted ✓" else "Battery: optimized (may delay the adapter)", color = if (free) C.text else C.lowAmber, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "With the phone locked in the car, Android's battery saving can pause the app, so the adapter connects only when you open it. " +
                                    "Set the battery use of this app to Unrestricted so it connects on its own.",
                                color = C.textFaint, fontSize = 11.sp,
                            )
                        }
                        if (!free) androidx.compose.material3.TextButton({
                            val i = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))
                            runCatching { ctx.startActivity(i) }
                        }) { Text("Open", color = C.obd, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
            // ---- Spoken alerts ----
            DashCard(Modifier.fillMaxWidth()) {
                Text("Sound alerts: own sound for each, words only the first time in a trip", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                listOf(
                    Triple("distracted", "Eyes off the road too long", settings.alertDistracted),
                    Triple("drowsy", "Drowsy: eyes closing or very sleepy", settings.alertDrowsy),
                    Triple("speed", "Average speed over the limit", settings.alertSpeed),
                ).forEach { (kind, label, on) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, color = C.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Switch(on, { v -> scope.launch { app.settingsRepo.setAlert(kind, v) } }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                    }
                }
                Text("The driver alerts need the cabin camera on. Sound plays through the phone or the car speakers, like music.", color = C.textFaint, fontSize = 11.sp)
            }
            // ---- Average speed check margin ----
            run {
                val u = settings.units
                val toUnit = { kmh: Double -> if (u.imperial) kmh / 1.609344 else kmh }
                val toKmh = { v: Double -> if (u.imperial) v * 1.609344 else v }
                var margin by androidx.compose.runtime.remember(settings.avgMarginKmh, u.imperial) { androidx.compose.runtime.mutableFloatStateOf(Math.round(toUnit(settings.avgMarginKmh)).toFloat()) }
                val max = if (u.imperial) 20f else 30f
                DashCard(Modifier.fillMaxWidth()) {
                    Text("Average speed check: warn above the limit + %.0f %s".format(java.util.Locale.US, margin, u.speedUnit), color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    androidx.compose.material3.Slider(
                        value = margin,
                        onValueChange = { margin = Math.round(it).toFloat().coerceIn(0f, max) },
                        onValueChangeFinished = { scope.launch { app.settingsRepo.setAvgMarginKmh(toKmh(margin.toDouble())) } },
                        valueRange = 0f..max, steps = max.toInt() - 1,
                        colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = C.obd, activeTrackColor = C.obd),
                    )
                    Text(
                        "For section speed cameras, which time the car between two points. Start the check on the Drive page at the entrance " +
                            "(or say \"Hey Drive, start average speed\") and stop it at the exit. The app warns out loud when the average goes over " +
                            "the posted limit plus this margin, and says how slow to go to get back under. Distance comes from GPS speed.",
                        color = C.textFaint, fontSize = 11.sp,
                    )
                }
            }
            // ---- Posted speed limits (OpenStreetMap) ----
            DashCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Speed limits from the map", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Shows the posted limit next to the speed gauge (with a red mark on the scale) and uses it in the average speed check, " +
                                "road by road. Limits come from OpenStreetMap (© OpenStreetMap contributors): they can be missing or outdated, " +
                                "and don't know work zones or variable signs, so the signs on the road always win. The map is downloaded " +
                                "while driving, about 2 km at a time, and kept on the phone for 30 days.",
                            color = C.textFaint, fontSize = 11.sp,
                        )
                    }
                    Switch(settings.speedLimits, { v -> scope.launch { app.settingsRepo.setSpeedLimits(v) } }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
            }
            // ---- Camera pictures to Gemini (questions, watch tasks) ----
            if (Edition.gemini) DashCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Camera to Gemini", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Lets Hey Drive answer questions about what the camera sees (\"what does that sign say?\") and watch for things " +
                                "(\"tell me when you see a large blue building on the right\"). Pictures go to Google's Gemini only while you ask " +
                                "a question or a watch is running (one picture every 2 seconds, at most 3 watches, 10 minutes each). Watches for " +
                                "things the phone already knows (a truck, a person, a stop sign) never send pictures. Uses your Gemini key's quota.",
                            color = C.textFaint, fontSize = 11.sp,
                        )
                    }
                    Switch(settings.cameraToGemini, { v -> scope.launch { app.settingsRepo.setCameraToGemini(v) } }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
            }
            // ---- Event clips (rear camera) ----
            run {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                    if (ok) scope.launch { app.settingsRepo.setEventClips(true) }
                }
                val recording by app.clips.recording.collectAsState()
                DashCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Event clips (rear camera)", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "During every trip (car on or moving, on any page), the rear camera records and keeps only the last 50 s. Each detected event saves a 12 s clip " +
                                    "(6 s before to 6 s after, no sound) to Downloads/dreyev-vlink/clips. Uses more battery and warms the phone. Off by default." +
                                    if (recording) " Recording now." else "",
                                color = C.textFaint, fontSize = 11.sp,
                            )
                        }
                        Switch(settings.eventClips, { v ->
                            val granted = ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                            if (v && !granted) askCamera.launch(android.Manifest.permission.CAMERA)
                            else scope.launch { app.settingsRepo.setEventClips(v) }
                        }, colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                    }
                }
            }
            DashCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Start when the phone starts", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("Reconnects to your adapter in the background after a restart. Off by default.", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.startAtBoot, { v -> scope.launch { app.settingsRepo.setStartAtBoot(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
            }

            // ---- Voice assistant ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Voice assistant · what can I ask?")
                if (app.assistant.wakeAvailable) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("“Hey Drive”", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("Say “Hey Drive” instead of tapping the mic, or ask in one go: “Hey Drive, show the tires”. It listens only while the car is on and the app is open, on the phone; that audio never leaves the phone. A green dot on the mic shows it is listening.", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.wakeWord, { v -> scope.launch { app.settingsRepo.setWakeWord(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
                if (app.assistant.wakeAvailable && settings.wakeWord) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Also when the car is off", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("Listen for “Hey Drive” whenever the app is open, e.g. to try it at a desk.", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.wakeWordAlways, { v -> scope.launch { app.settingsRepo.setWakeWordAlways(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
                if (app.assistant.wakeChoice && settings.wakeWord) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Quiet listening (your voice)", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("A small model trained on your recordings listens without beeping; the phone's speech recognition only double-checks when it thinks it heard “Hey Drive”. Turn off to use the recognizer all the time (works for any voice, but beeps).", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.wakeQuiet, { v -> scope.launch { app.settingsRepo.setWakeQuiet(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
                if (Edition.gemini) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Gemini voice answers", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("Questions get a faster, natural spoken answer from Gemini Live. Turn off to use the phone's own voice. Quick commands (pages, settings, mark) always run on the phone.", color = C.textFaint, fontSize = 11.sp)
                    }
                    Switch(settings.liveVoice, { v -> scope.launch { app.settingsRepo.setLiveVoice(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
                Text("Tap the mic next to Settings and speak. Answers are read aloud and shown at the top." + if (Edition.gemini) " Questions go to Google Gemini with the car's current readings." else "", color = C.textFaint, fontSize = 12.sp)
                if (Edition.voiceModel) ActionButton("Teach “Hey Drive” your voice (3 min)", C.obd) { showVoice = true }
                VoiceHelp.forEach { (title, body) ->
                    Column {
                        Text(title, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(body, color = C.textDim, fontSize = 13.sp)
                    }
                }
            }

            // ---- Adapter speed ----
            DashCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Fast adapter mode", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "On connect, the app tests which speed-ups your adapter handles and uses only those. Turn off if readings look wrong. Applies at the next connect.",
                            color = C.textFaint, fontSize = 11.sp,
                        )
                    }
                    Switch(settings.fastAdapter, { v -> scope.launch { app.settingsRepo.setFastAdapter(v) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = C.obd, checkedThumbColor = C.bg))
                }
                state.link.adapterNote?.let { Text(it, color = C.textDim, fontSize = 11.sp) }
            }

            // ---- About ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("About")
                Text("dreyev VLink ${com.dreyev.vlink.BuildConfig.VERSION_NAME}", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("Built with open-source software (Apache 2.0, MIT, BSD) and the Google Maps SDK.", color = C.textFaint, fontSize = 11.sp)
                ActionButton("Open-source licenses", C.textDim) { showLicenses = true }
            }

            // ---- Close ----
            DashCard(Modifier.fillMaxWidth()) {
                SectionLabel("Close app")
                Text("Disconnects from the adapter, stops GPS and the background service, and closes the app. Open it again any time.", color = C.textFaint, fontSize = 11.sp)
                ActionButton("Close app", C.red) {
                    app.shutdown()
                    (context as? android.app.Activity)?.finishAndRemoveTask()
                }
            }
            Text("Trip logs are saved to Downloads/dreyev-vlink as CSV.", color = C.textFaint, fontSize = 11.sp, modifier = Modifier.padding(bottom = 24.dp))
        }
    }
}

/** Where docs/privacy-policy.html is published; Google Play needs the same address in the listing. */
const val PRIVACY_URL = "https://dreyev-web.appspot.com/vlink-privacy"

@Composable
fun PrivacyLink() {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    var failed by remember { mutableStateOf(false) }
    ActionButton("Privacy policy", C.textDim) {
        // No browser on the phone: show the address instead.
        failed = try { uri.openUri(PRIVACY_URL); false } catch (_: Exception) { true }
    }
    if (failed) Text(PRIVACY_URL, color = C.textDim, fontSize = 13.sp)
    // The policy is the public app's; the AA test app does one thing more.
    if (com.dreyev.vlink.data.Edition.gemini) Text(
        "This test version also sends your questions to Google Gemini, with camera pictures if you turn that on.",
        color = C.textFaint, fontSize = 13.sp,
    )
}

private fun previewRows(u: UnitPrefs) = listOf(
    "Speed" to "${u.fmtSpeed(75.6)} ${u.speedUnit}",
    "Odometer" to "${u.fmtOdometer(77591.9)} ${u.distanceUnit}",
    "Tire pressure" to "${u.fmtTire(242.7)} ${u.tirePressureUnit}",
    "Brake pressure" to "${UnitPrefs.fmt(u.brakePressure(40.0), 0)} ${u.brakePressureUnit}",
    "Acceleration" to "0.21 g · ${UnitPrefs.fmt(u.accelMs2(0.21 * 9.80665), 1)} ${u.accelUnit}",
    "Altitude" to u.fmtAltitude(4.0),
    "Outside temp" to u.fmtTemp(23.3),
    "Tire temp" to u.fmtTemp(31.1),
)

@Composable
private fun Segmented(options: List<Pair<String, Boolean>>, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, C.border, RoundedCornerShape(12.dp)).padding(3.dp)) {
        options.forEachIndexed { i, (label, sel) ->
            Box(
                Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(if (sel) C.selected else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (sel) C.obd else C.textMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, detail: String = "", onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(if (selected) C.selected else Color.Transparent)
            .clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(16.dp).clip(RoundedCornerShape(8.dp)).border(2.dp, if (selected) C.obd else C.tick, RoundedCornerShape(8.dp)).padding(4.dp)) {
            if (selected) Box(Modifier.fillMaxSize().clip(RoundedCornerShape(4.dp)).background(C.obd))
        }
        Column {
            Text(label, color = if (selected) C.obd else C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            if (detail.isNotBlank()) Text(detail, color = C.textFaint, fontSize = 10.sp, maxLines = 2)
        }
    }
}

@Composable
private fun DeviceRow(d: AdapterDevice, saved: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).background(C.cardInner)
            .border(1.dp, if (saved) C.obd else C.border, RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(d.name, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                listOfNotNull(if (d.kind == LinkKind.BLE) "Bluetooth LE" else "Bluetooth Classic", if (d.bonded) "paired" else null, if (saved) "last used" else null, d.address).joinToString(" · "),
                color = C.textFaint, fontSize = 11.sp,
            )
        }
        if (d.looksLikeObd) Badge("OBD", C.obd, false)
        Text("  Connect", color = C.obd, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun ActionButton(label: String, color: Color, filled: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(if (filled) color else Color.Transparent)
            .border(1.dp, color, RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (filled) C.bg else color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
}

/** The third-party notices (assets/third_party_notices.txt, made by tools/licenses). */
@Composable
internal fun LicensesScreen(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.activity.compose.BackHandler { onBack() }
    val text = remember {
        try { context.assets.open("third_party_notices.txt").bufferedReader().use { it.readText() } }
        catch (e: Exception) { "Could not open the license list: ${e.message}" }
    }
    Column(Modifier.fillMaxSize().background(C.bg)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Text("‹", color = C.text, fontSize = 26.sp) }
            Text("Open-source licenses", color = C.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        // Long and plain: a lazy list of blocks keeps scrolling smooth. "== x ==" lines are headings.
        val blocks = remember(text) { licenseBlocks(text) }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(blocks.size) { i ->
                val (heading, t) = blocks[i]
                Text(
                    t, color = if (heading) C.text else C.textDim, fontSize = if (heading) 15.sp else 11.sp,
                    fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal,
                    fontFamily = if (heading) null else androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = if (heading) Modifier.padding(top = 8.dp) else Modifier,
                )
            }
            item { Box(Modifier.padding(bottom = 24.dp)) }
        }
    }
}

/** (heading?, text) blocks of the notices file. */
internal fun licenseBlocks(text: String): List<Pair<Boolean, String>> {
    val out = ArrayList<Pair<Boolean, String>>()
    val buf = StringBuilder()
    fun flush() { if (buf.isNotBlank()) out += false to buf.toString().trimEnd(); buf.clear() }
    for (line in text.lines()) {
        val t = line.trim()
        when {
            t.startsWith("==") && t.endsWith("==") -> { flush(); out += true to t.trim('=', ' ') }
            t.isNotEmpty() && t.all { it == '-' } -> flush()
            else -> { if (t.isEmpty()) { flush() } else buf.appendLine(line) }
        }
    }
    flush()
    return out
}
