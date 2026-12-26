package com.dreyev.vlink.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.LiveDetector
import com.dreyev.vlink.obd.TrackedVehicle
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val TtcRed = Color(0xFFFF4D4D)
private val TtcAmber = Color(0xFFFFB020)
private val TtcGreen = Color(0xFF3DDC84)
private val SignBlue = Color(0xFF7FD3FF)
/** The area where objects count as "in our path" (TTC colors, Ahead): a light amber tint. */
private val PathFill = Color(0x30FFB020)
/** Our lane between its two lines: a light green. */
private val LaneFill = Color(0x243DDC84)
private val LaneLineColor = Color(0xFF7CFFB2)

/** Box color: traffic lights and stop signs blue; anything else by its time to collision. */
fun boxColor(v: TrackedVehicle): Color = if (v.group == com.dreyev.vlink.obd.ObjectGroup.SIGN) SignBlue else ttcColor(v.ttcS)

/** Box color: red under 2 s to collision, amber under 4 s, green otherwise. */
fun ttcColor(ttc: Float?): Color = when {
    ttc == null -> TtcGreen
    ttc < 2f -> TtcRed
    ttc < 4f -> TtcAmber
    else -> TtcGreen
}

/** Cut-in: red when the vehicle will be in our lane within 1.5 s, amber otherwise. */
fun cutInColor(c: com.dreyev.vlink.obd.CutInEstimator.CutIn): Color = if (c.enterS < 1.5f) TtcRed else TtcAmber

/** In our path: in our lane when the lane lines are known, else in the middle third of the frame. */
fun inPath(f: LiveDetector.Frame, v: TrackedVehicle): Boolean = f.inPath(v)

/** The object straight ahead: the nearest one in our path (signs aside). */
fun vehicleAhead(f: LiveDetector.Frame): TrackedVehicle? = f.ahead()

/** "0.4 m right" of the lane center, or "centered". */
fun laneText(offsetM: Float): String = when {
    abs(offsetM) < 0.2f -> "centered"
    offsetM > 0 -> "%.1f m right".format(offsetM)
    else -> "%.1f m left".format(-offsetM)
}

/**
 * Camera page on the car screen: the picture only while the car is stopped (setting up the phone
 * mount); moving, just a line saying so. Detection keeps running either way.
 */
@Composable
fun CarCameraPage(app: VLinkApp) {
    val s by app.store.state.collectAsState()
    val now = System.currentTimeMillis()
    val speed = s.speedKmh?.takeIf { now - it.timeMs < 5_000 }?.value ?: s.gps?.takeIf { now - it.timeMs < 5_000 }?.value?.speedKmh ?: 0.0
    // A little hysteresis so it doesn't flicker when creeping.
    var parked by remember { mutableStateOf(true) }
    parked = if (parked) speed < 8.0 else speed < 3.0
    if (parked) CameraPage(app)
    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("The camera picture shows when the car is stopped.\nDetection is still running.", color = C.textDim, fontSize = 18.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** Camera page: asks for the camera, runs the detector while the page is on screen. */
@Composable
fun CameraPage(app: VLinkApp, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    // The car screen has no activity to ask for permissions from (the phone asks).
    val ask = if (androidx.activity.compose.LocalActivityResultRegistryOwner.current != null)
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it } else null
    val frame by app.vision.frame.collectAsState()
    val error by app.vision.error.collectAsState()
    if (granted) {
        val owner = LocalLifecycleOwner.current
        val view = LocalView.current
        DisposableEffect(owner) {
            @Suppress("DEPRECATION")
            val rotation = view.display?.rotation ?: (ctx.getSystemService(WindowManager::class.java).defaultDisplay.rotation)
            val obs = LifecycleEventObserver { _, e ->
                if (e == Lifecycle.Event.ON_START) app.vision.start(LiveDetector.USER_PAGE, rotation)
                if (e == Lifecycle.Event.ON_STOP) app.vision.stop(LiveDetector.USER_PAGE)
            }
            owner.lifecycle.addObserver(obs)
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) app.vision.start(LiveDetector.USER_PAGE, rotation)
            onDispose { owner.lifecycle.removeObserver(obs); app.vision.stop(LiveDetector.USER_PAGE) }
        }
        // Watching the camera isn't touching the screen: keep it on while this page is open
        // (elsewhere the phone's own screen timeout applies).
        // After a trip the phone may lock again, which also stops the page's camera.
        val parked by app.trip.parked.collectAsState()
        DisposableEffect(view, parked) {
            view.keepScreenOn = !parked
            onDispose { view.keepScreenOn = false }
        }
        // The app handles rotation itself (no restart), so tell the camera when the phone turns.
        val orientation = androidx.compose.ui.platform.LocalConfiguration.current.orientation
        androidx.compose.runtime.LaunchedEffect(orientation) { view.display?.rotation?.let { app.vision.setRotation(it) } }
        val settings by app.settings.collectAsState()
        androidx.compose.runtime.LaunchedEffect(settings.visionAccurate) { app.vision.setAccurate(settings.visionAccurate) }
        androidx.compose.runtime.LaunchedEffect(settings.visionGpu) { app.vision.setGpu(settings.visionGpu) }
        androidx.compose.runtime.LaunchedEffect(settings.visionLanes) { app.vision.setLanes(settings.visionLanes) }
        val gpuCrashed by app.vision.gpuCrashed.collectAsState()
        // After a GPU crash the setting goes back to CPU, so the page opens without crashing again.
        androidx.compose.runtime.LaunchedEffect(gpuCrashed) { if (gpuCrashed != null) app.settingsRepo.setVisionGpu(false) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        // Cabin camera (driver attention) runs with the page too when its setting is on.
        DisposableEffect(owner, settings.cabinCamera) {
            @Suppress("DEPRECATION")
            val rotation = view.display?.rotation ?: (ctx.getSystemService(WindowManager::class.java).defaultDisplay.rotation)
            // Like the road camera: stop when the app goes to the background (Dec 15: the cabin
            // camera ran for an hour after the trip because the page stayed "open" behind the lock screen).
            val obs = LifecycleEventObserver { _, e ->
                if (settings.cabinCamera && e == Lifecycle.Event.ON_START) app.driverCam.start(com.dreyev.vlink.data.DriverCam.USER_PAGE, rotation)
                if (e == Lifecycle.Event.ON_STOP) app.driverCam.stop(com.dreyev.vlink.data.DriverCam.USER_PAGE)
            }
            owner.lifecycle.addObserver(obs)
            if (settings.cabinCamera && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) app.driverCam.start(com.dreyev.vlink.data.DriverCam.USER_PAGE, rotation)
            onDispose { owner.lifecycle.removeObserver(obs); app.driverCam.stop(com.dreyev.vlink.data.DriverCam.USER_PAGE) }
        }
        androidx.compose.runtime.LaunchedEffect(orientation) { view.display?.rotation?.let { app.driverCam.setRotation(it) } }
        Box(modifier.fillMaxSize()) {
        CameraView(frame, error, Modifier.fillMaxSize(), settings.units.temp == com.dreyev.vlink.obd.TempUnit.F,
            gpuNote = gpuCrashed?.let { "The GPU crashed the app last time, so the camera is back on CPU." },
            gpuOn = settings.visionGpu && gpuCrashed == null, lanesOn = settings.visionLanes, lanesDraw = settings.visionLanesDraw, laneArea = settings.visionLaneArea, laneFill = settings.visionLaneFill,
            onLaneFill = { v -> scope.launch { app.settingsRepo.setVisionLaneFill(v) } },
            onLanes = { on, lines, area -> scope.launch { app.settingsRepo.setVisionLanes(on); app.settingsRepo.setVisionLanesDraw(lines); app.settingsRepo.setVisionLaneArea(area) } },
            onGpu = { v -> if (v) app.vision.retryGpu(); scope.launch { app.settingsRepo.setVisionGpu(v) } },
            onAccurate = { v -> scope.launch { app.settingsRepo.setVisionAccurate(v) } },
            // The cabin camera is off on a new install; here it's easy to find.
            cabinOn = settings.cabinCamera, onCabin = { v -> scope.launch { app.settingsRepo.setCabinCamera(v) } },
            // Portrait: a low strip under the picture; landscape: the tall panel in the right band.
            driver = if (settings.cabinCamera) { m, wide -> DriverPanel(app.driverCam, m, wide = wide) } else null,
        )
        }
    } else {
        Column(modifier.fillMaxSize().background(C.bg).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("The Camera page finds vehicles ahead with the rear camera, on the phone (nothing is uploaded).", color = C.text, fontSize = 18.sp, textAlign = TextAlign.Center)
            ActionButton("Allow camera", C.obd, filled = true) { ask?.launch(Manifest.permission.CAMERA) }
        }
    }
}

/** The camera frame with a box, type, distance and time to collision on each vehicle. */
@Composable
fun CameraView(frame: LiveDetector.Frame?, error: String?, modifier: Modifier = Modifier, fahrenheit: Boolean = true, gpuNote: String? = null, gpuOn: Boolean = false, lanesOn: Boolean = true, lanesDraw: Boolean = true, laneArea: Boolean = true, laneFill: Boolean = true, onLaneFill: ((Boolean) -> Unit)? = null,
    onLanes: ((on: Boolean, lines: Boolean, area: Boolean) -> Unit)? = null,
    onGpu: ((Boolean) -> Unit)? = null, onAccurate: ((Boolean) -> Unit)? = null,
    cabinOn: Boolean = false, onCabin: ((Boolean) -> Unit)? = null,
    /** The cabin camera panel, placed by the page: (modifier, wide strip). */
    driver: (@Composable (Modifier, Boolean) -> Unit)? = null) {
    val tm = rememberTextMeasurer()
    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (frame == null) {
            Text(error ?: "Starting camera…", color = Color.White, fontSize = 18.sp, modifier = Modifier.align(Alignment.Center))
        } else {
            Canvas(Modifier.fillMaxSize()) {
                val img = frame.image
                val k = min(size.width / img.width, size.height / img.height)
                val dw = img.width * k; val dh = img.height * k
                val ox = (size.width - dw) / 2; val oy = (size.height - dh) / 2
                drawImage(img.asImageBitmap(), dstOffset = IntOffset(ox.toInt(), oy.toInt()), dstSize = IntSize(dw.toInt(), dh.toInt()))
                // The lane model's own view: every marking it sees (yellow) and the road (faint blue).
                // Lines and area can each be hidden: the lanes still decide what's in our path and
                // what cuts in, they just aren't drawn.
                val ov = frame.laneOverlay.takeIf { lanesDraw }; val rc = frame.laneRect
                if (ov != null && rc != null) drawImage(
                    ov.asImageBitmap(), dstOffset = IntOffset((ox + rc.left * k).toInt(), (oy + rc.top * k).toInt()),
                    dstSize = IntSize((rc.width() * k).toInt(), (rc.height() * k).toInt()),
                )
                frame.lanes?.let { ln ->
                    val p = { x: Float, y: Float -> Offset(ox + x * k, oy + y * k) }
                    val l = ln.left; val rt = ln.right
                    // Our lane, line to line.
                    if (laneFill && l != null && rt != null) {
                        val y0 = ln.yTop
                        val ya = (0..16).map { y0 + (ln.yBottom - y0) * it / 16f }
                        val path = androidx.compose.ui.graphics.Path().apply {
                            ya.forEachIndexed { i, y -> p(ln.xAt(l, y), y).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
                            ya.reversed().forEach { y -> p(ln.xAt(rt, y), y).let { lineTo(it.x, it.y) } }
                            close()
                        }
                        drawPath(path, LaneFill)
                    }
                    // The "in our path" area: exactly what [LaneResult.inLane] tests (line to line,
                    // below the horizon).
                    if (laneArea && l != null && rt != null) {
                        val y0 = max(ln.yTop, ln.horizonY)
                        val ya = (0..16).map { y0 + (ln.yBottom - y0) * it / 16f }
                        val path = androidx.compose.ui.graphics.Path().apply {
                            ya.forEachIndexed { i, y -> p(ln.xAt(l, y), y).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
                            ya.reversed().forEach { y -> p(ln.xAt(rt, y), y).let { lineTo(it.x, it.y) } }
                            close()
                        }
                        drawPath(path, PathFill)
                    }
                    // Our lane's lines: solid where seen, dashed where guessed.
                    val ys = (0..16).map { ln.yTop + (ln.yBottom - ln.yTop) * it / 16f }
                    if (lanesDraw) for (line in listOfNotNull(l, rt)) {
                        val path = androidx.compose.ui.graphics.Path().apply {
                            ys.forEachIndexed { i, y -> p(ln.xAt(line, y), y).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
                        }
                        drawPath(
                            path, LaneLineColor,
                            style = Stroke(
                                4.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                pathEffect = if (line.inferred) androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14.dp.toPx(), 10.dp.toPx())) else null,
                            ),
                        )
                    }
                }
                val label = TextStyle(color = Color.Black, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                // Farthest first, so the nearest vehicle's label is drawn on top.
                for (v in frame.vehicles.sortedByDescending { it.distanceM ?: 0f }) {
                    if (v.hits < 2) continue
                    val b = v.box
                    // Outside our path (next lane, sidewalk): thinner and faded, never red.
                    val mine = v.group == com.dreyev.vlink.obd.ObjectGroup.SIGN || inPath(frame, v)
                    val cut = if (mine) null else frame.cutIns[v.id]
                    val col = when {
                        cut != null -> cutInColor(cut)
                        mine -> boxColor(v)
                        else -> Color(0xFFB8C2CC).copy(alpha = 0.75f)
                    }
                    val tl = Offset(ox + b.left * k, oy + b.top * k)
                    drawRect(col, tl, Size(b.width * k, b.height * k), style = Stroke(if (mine || cut != null) 3.dp.toPx() else 1.5.dp.toPx()))
                    val text = buildString {
                        append(b.label)
                        v.distanceM?.let { append(" · %.0f m".format(it)) }
                        if (cut != null) append(" · cutting in %.1f s".format(cut.enterS))
                        else v.ttcS?.let { append(" · TTC %.1f s".format(it)) }
                    }
                    val m = tm.measure(text, label)
                    val ty = (tl.y - m.size.height - 2.dp.toPx()).coerceAtLeast(oy)
                    val lw = m.size.width + 8.dp.toPx()
                    val tx = tl.x.coerceAtMost(size.width - lw).coerceAtLeast(0f)
                    drawRect(col, Offset(tx, ty), Size(lw, m.size.height.toFloat()))
                    drawText(m, topLeft = Offset(tx + 4.dp.toPx(), ty))
                }
            }
            @Composable fun infoCards(m: Modifier) = Column(m.widthIn(max = 175.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val card = Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000)).padding(horizontal = 14.dp, vertical = 8.dp)
                vehicleAhead(frame)?.let { v ->
                    Column(card) {
                        Text("Ahead in lane", color = Color(0xFFB8C2CC), fontSize = 14.sp)
                        Text("%.0f m".format(v.distanceM), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Text(v.ttcS?.let { "TTC %.1f s".format(it) } ?: "not closing", color = ttcColor(v.ttcS), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                // The soonest vehicle moving into our lane: side, time until it's in, and its gap.
                val soonest = frame.vehicles.mapNotNull { v -> frame.cutIns[v.id]?.let { v to it } }.minByOrNull { it.second.enterS }
                soonest?.let { (v, c) ->
                    val side = if ((v.box.left + v.box.right) / 2 < frame.image.width / 2f) "left" else "right"
                    Column(card) {
                        Text("Cut-in from $side", color = cutInColor(c), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (c.enterS < 0.2f) "now" else "in %.1f s".format(c.enterS), color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                        Text(v.box.label + (v.distanceM?.let { " · %.0f m".format(it) } ?: "") + " · %.1f m/s".format(c.speedMs), color = Color(0xFFB8C2CC), fontSize = 14.sp, maxLines = 1)
                    }
                }
                // During a cut-in its card takes the lane card's place (no room for three on a landscape phone).
                if (soonest == null) frame.lanes?.offsetM?.let { off ->
                    Column(card) {
                        Text("Lane", color = Color(0xFFB8C2CC), fontSize = 14.sp)
                        Text(laneText(off), color = if (abs(off) > 0.8f) TtcAmber else Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            @Composable fun statsBox(m: Modifier, compact: Boolean = false) = Column(m.clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 4.dp)) {
                val dim = Color(0xFFDDE3E9)
                Text(
                    if (compact) "%s · %.0f fps · %d ms".format(frame.processor, frame.fps, frame.inferMs)
                    else "%d×%d → %d px · %s · %.0f fps · %d ms per frame".format(frame.camW, frame.camH, frame.modelPx, frame.processor, frame.fps, frame.inferMs),
                    color = dim, fontSize = 13.sp,
                )
                frame.load?.let { l ->
                    androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        l.cpuPct?.let { Text("CPU %.0f%%".format(it), color = dim, fontSize = 13.sp) }
                        l.headroomPct?.let { h ->
                            Text("Heat %.0f%%".format(h), color = if (h >= 90f) TtcRed else if (h >= 70f) TtcAmber else TtcGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                        l.batteryC?.let { c -> Text("Battery " + if (fahrenheit) "%.0f °F".format(c * 9 / 5 + 32) else "%.0f °C".format(c), color = dim, fontSize = 13.sp) }
                    }
                }
                frame.laneInfo?.let { Text(it, color = dim, fontSize = 13.sp) }
                Text(if (compact) "Approximate · passenger view only" else "Distances approximate · passenger view only", color = Color(0xFFB8C2CC), fontSize = if (compact) 11.sp else 12.sp)
            }
            @Composable fun controls(m: Modifier, end: Boolean) = if (onAccurate == null) Unit else Column(m, verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = if (end) Alignment.End else Alignment.Start) {
                    Segmented(listOf(false to "Fast", true to "Accurate"), frame.accurate, onAccurate)
                    // Sideways the left band is full, so there it goes over the driver panel on the right.
                    if (onCabin != null && end) Segmented(listOf(false to "Cabin off", true to "Cabin on"), cabinOn, onCabin)
                    if (onGpu != null) Segmented(listOf(false to "Lanes CPU", true to "Lanes GPU"), gpuOn, onGpu)
                    if (onLanes != null) {
                        Segmented(listOf(false to "Lanes off", true to "Lanes on"), lanesOn) { onLanes(it, lanesDraw, laneArea) }
                        // What to draw (the lanes are used either way): the lines, the "in our path" area.
                        if (lanesOn) {
                            Toggles(listOf("Lines" to lanesDraw, "Lane" to laneFill, "Path" to laneArea)) { i, v ->
                                when (i) { 0 -> onLanes(true, v, laneArea); 1 -> onLaneFill?.invoke(v); else -> onLanes(true, lanesDraw, v) }
                            }
                        }
                    }
                    gpuNote?.let {
                        Text(it, color = TtcAmber, fontSize = 13.sp, modifier = Modifier.widthIn(max = 220.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xCC000000)).padding(6.dp))
                    }
                }

            // Where the picture sits: in portrait the free space is below it, in landscape the bands
            // at its sides. Buttons, figures and the driver panel go there, so the road stays clear
            // and they don't cover each other (Roberto, Dec 15).
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val landscape = maxWidth > maxHeight
                val aspect = frame.image.width.toFloat() / frame.image.height
                val band = ((maxWidth - minOf(maxWidth, maxHeight * aspect)) / 2).coerceAtLeast(0.dp)
                if (!landscape) {
                    infoCards(Modifier.align(Alignment.TopStart).padding(12.dp))
                    controls(Modifier.align(Alignment.TopEnd).padding(8.dp), end = true)
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        statsBox(Modifier)
                        driver?.invoke(Modifier.fillMaxWidth(), true)
                    }
                } else {
                    // Left band: buttons on top, figures at the bottom. Right band: the driver panel.
                    controls(Modifier.align(Alignment.TopStart).padding(6.dp).widthIn(max = maxOf(band - 8.dp, 150.dp)), end = false)
                    statsBox(Modifier.align(Alignment.BottomStart).padding(6.dp).widthIn(max = maxOf(band - 8.dp, 200.dp)), compact = true)
                    infoCards(Modifier.align(Alignment.TopStart).padding(start = band + 10.dp, top = 10.dp))
                    driver?.invoke(Modifier.align(Alignment.BottomEnd).padding(6.dp), false)
                    if (onCabin != null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                        Segmented(listOf(false to "Cabin off", true to "Cabin on"), cabinOn, onCabin)
                    }
                }
            }
        }
    }
}

/** Independent on/off pills in one bar. */
@Composable
private fun Toggles(items: List<Pair<String, Boolean>>, onToggle: (Int, Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0xCC000000)).padding(3.dp)) {
        items.forEachIndexed { i, (name, on) ->
            Box(
                Modifier.clip(RoundedCornerShape(999.dp)).background(if (on) Color(0xFF2A3A4A) else Color.Transparent)
                    .clickable { onToggle(i, !on) }.padding(horizontal = 9.dp, vertical = 5.dp),
            ) { Text((if (on) "✓ " else "") + name, color = if (on) Color(0xFF4CC9F0) else Color(0xFFDDE3E9), fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, current: T, onPick: (T) -> Unit) {
    androidx.compose.foundation.layout.Row(Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0xCC000000)).padding(3.dp)) {
        options.forEach { (v, name) ->
            val sel = v == current
            Box(
                Modifier.clip(RoundedCornerShape(999.dp)).background(if (sel) Color(0xFF2A3A4A) else Color.Transparent)
                    .clickable { onPick(v) }.padding(horizontal = 9.dp, vertical = 5.dp),
            ) { Text(name, color = if (sel) Color(0xFF4CC9F0) else Color(0xFFDDE3E9), fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** Cabin camera: a small mirrored view of the driver with the eye points, and the attention readout. */
@Composable
fun DriverPanel(cam: com.dreyev.vlink.data.DriverCam, modifier: Modifier = Modifier, wide: Boolean = false) {
    DisposableEffect(cam) { cam.viewers.incrementAndGet(); onDispose { cam.viewers.decrementAndGet() } }
    val st by cam.state.collectAsState()
    val v by cam.view.collectAsState()
    val note by cam.note.collectAsState()
    val err by cam.error.collectAsState()
    DriverPanelContent(st, v, note ?: err, modifier, wide)
}

fun attentionColor(a: com.dreyev.vlink.obd.Attention?): Color = when (a) {
    com.dreyev.vlink.obd.Attention.ATTENTIVE -> Color(0xFF4CD964)
    com.dreyev.vlink.obd.Attention.GLANCING, com.dreyev.vlink.obd.Attention.TIRED -> TtcAmber
    com.dreyev.vlink.obd.Attention.DISTRACTED, com.dreyev.vlink.obd.Attention.DROWSY -> TtcRed
    else -> Color(0xFFB0B0B0)
}

@Composable
fun DriverPanelContent(
    st: com.dreyev.vlink.obd.DriverState?, v: com.dreyev.vlink.data.DriverCam.View?, note: String?,
    modifier: Modifier = Modifier,
    /** Portrait Camera page: one low strip across the bottom (over the hood), so the road stays clear. */
    wide: Boolean = false,
) {
    // Fixed size throughout: every row has a reserved slot, so nothing jumps when a line comes or goes.
    val small = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 11.sp, lineHeight = 13.sp)
    @Composable fun line(t: String, color: Color = Color.White, lines: Int = 1, style: androidx.compose.ui.text.TextStyle = small) =
        Text(t, style = style.copy(color = color), minLines = lines, maxLines = lines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    // The face fills its box: the picture is cropped to a window around the face (smoothed so it
    // doesn't jitter), instead of fitting the whole cabin frame with black around it.
    val crop = remember { FloatArray(4) { Float.NaN } }   // window x, y, w, h in bitmap pixels
    @Composable fun face(m: Modifier) = androidx.compose.foundation.layout.BoxWithConstraints(m.clipToBounds(), contentAlignment = Alignment.Center) {
            if (v != null) {
                val bmp = v.bitmap
                val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
                val slot = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight && constraints.maxHeight > 0)
                    constraints.maxWidth.toFloat() / constraints.maxHeight else bw / bh
                val target = faceWindow(v.faceBox, bw, bh, slot)
                if (crop[0].isNaN() || kotlin.math.abs(crop[2] / crop[3] - slot) > 0.01f) target.copyInto(crop)
                else for (i in 0..3) crop[i] += (target[i] - crop[i]) * 0.35f
                val (wx, wy, ww, wh) = crop.toList()
                val image = remember(bmp) { bmp.asImageBitmap() }
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize().graphicsLayer { scaleX = -1f }) {   // mirrored, like a selfie
                    val kx = size.width / ww; val ky = size.height / wh
                    fun fx(x: Float) = (x * bw - wx) * kx
                    fun fy(y: Float) = (y * bh - wy) * ky
                    drawImage(
                        image, dstOffset = androidx.compose.ui.unit.IntOffset((-wx * kx).toInt(), (-wy * ky).toInt()),
                        dstSize = androidx.compose.ui.unit.IntSize((bw * kx).toInt(), (bh * ky).toInt()),
                        filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium,
                    )
                        // Eye points: green = eyes open, red = closed (this frame).
                        // Each eye by its own score, to check one eye at a time (e.g. with the head turned).
                        fun eyeColor(score: Double?, level: Double) = when {
                            st?.face != true || score == null -> Color(0xFFB0B0B0)
                            score >= level -> TtcRed
                            else -> Color(0xFF4CD964)
                        }
                        val cl = eyeColor(st?.eyeLeft, st?.closedLevelLeft ?: 1.0); val cr = eyeColor(st?.eyeRight, st?.closedLevelRight ?: 1.0)
                        v.eyeLeft.forEach { (x, y) -> drawCircle(cl, 2.dp.toPx(), androidx.compose.ui.geometry.Offset(fx(x), fy(y))) }
                        v.eyeRight.forEach { (x, y) -> drawCircle(cr, 2.dp.toPx(), androidx.compose.ui.geometry.Offset(fx(x), fy(y))) }
                        // Mouth: amber ring while open wide, red during a yawn.
                        val mo = st?.mouthOpen ?: 0.0
                        val mb = v.mouth
                        if (mb != null && st?.face == true && (st.yawning || mo >= com.dreyev.vlink.obd.DriverMonitor.YAWN_OPEN)) {
                            val pad = 0.25f
                            val w = fx(mb.right) - fx(mb.left); val h = fy(mb.bottom) - fy(mb.top)
                            drawOval(
                                if (st.yawning) TtcRed else TtcAmber,
                                topLeft = androidx.compose.ui.geometry.Offset(fx(mb.left) - w * pad, fy(mb.top) - h * pad),
                                size = androidx.compose.ui.geometry.Size(w * (1 + 2 * pad), h * (1 + 2 * pad)),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()),
                            )
                        }
                        // Facing direction: one arrow out of the face from the nose; green = on the road,
                        // amber = looking away, red = away too long.
                        if (v.axes.size == 4) {
                            val o = androidx.compose.ui.geometry.Offset(fx(v.axes[0].first), fy(v.axes[0].second))
                            val e = androidx.compose.ui.geometry.Offset(fx(v.axes[3].first), fy(v.axes[3].second))
                            val col = when {
                                st?.attention == com.dreyev.vlink.obd.Attention.DISTRACTED -> TtcRed
                                st?.onRoad == false -> TtcAmber
                                st?.onRoad == true -> Color(0xFF4CD964)
                                else -> Color(0xFFB0B0B0)
                            }
                            drawLine(col, o, e, 3.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
                            drawCircle(col, 3.5.dp.toPx(), e)
                        }
                }
            }
    }
    val title: String; val titleColor: Color
    when {
        note != null -> { title = "Cabin camera"; titleColor = TtcAmber }
        st == null -> { title = "Starting…"; titleColor = Color.White }
        else -> { title = st.attention.label; titleColor = attentionColor(st.attention) }
    }
    val reason = st?.reason?.takeIf { st.attention == com.dreyev.vlink.obd.Attention.DROWSY || st.attention == com.dreyev.vlink.obd.Attention.TIRED }
    val rows = MutableList(SLOT_ROWS) { "" }
    if (st != null) {
        // Fixed order: each fact always sits on the same row.
        if (st.yawOffDeg != null && st.pitchOffDeg != null) rows[0] =
            "Look: %.0f° %s, %.0f° %s".format(kotlin.math.abs(st.yawOffDeg!!), if (st.yawOffDeg!! >= 0) "left" else "right",
                kotlin.math.abs(st.pitchOffDeg!!), if (st.pitchOffDeg!! >= 0) "up" else "down")
        if (st.eyeLeft != null && st.eyeRight != null) rows[1] = "Eyes L %.0f/%.0f R %.0f/%.0f%%".format(st.eyeLeft!! * 100, st.closedLevelLeft * 100, st.eyeRight!! * 100, st.closedLevelRight * 100)
        else st.eyeScore?.let { rows[1] = (if (st.eyesClosed) "Eyes closed" else "Eyes open") + " %.0f%% (≥ %.0f%%)".format(it * 100, st.closedLevel * 100) }
        rows[2] = if (st.glanceS >= 0.3) "Looking away %.1f / %.1f s".format(st.glanceS, st.glanceLimitS) else ""
        st.perclos?.let { rows[3] = "Closed %.0f%% of last min".format(it * 100) }
        st.blinksPerMin?.let { b -> rows[4] = "%.0f blinks/min".format(b) + (st.meanBlinkMs?.let { " · %.0f ms".format(it) } ?: "") }
        rows[5] = if (st.longestGlance30S >= 1.0) "Longest away %.1f s".format(st.longestGlance30S) else ""
        st.mouthOpen?.let { rows[7] = (if (st.yawning) "Yawning" else "Mouth") + " %.0f%%".format(it * 100) }
        rows[6] = listOfNotNull(
            st.microsleeps5Min.takeIf { it > 0 }?.let { "$it microsleep" + if (it > 1) "s" else "" },
            st.yawns15Min.takeIf { it > 0 }?.let { "$it yawn" + if (it > 1) "s" else "" },
        ).joinToString(" · ")
    }
    val footer = v?.let { "face %d ms · %.0f/s".format(it.ms, it.fps) } ?: ""
    val titleStyle = small.copy(fontSize = 14.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
    if (wide) {
        Row(
            modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xB3000000)).padding(6.dp).height(WIDE_H),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            face(Modifier.width(72.dp).fillMaxHeight())
            Box(Modifier.size(54.dp), contentAlignment = Alignment.Center) { if (st != null) LookDial(st, Modifier.size(54.dp)) }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                line(title, titleColor, 2, titleStyle.copy(fontSize = 13.sp, lineHeight = 15.sp))
                KssBar(st?.kss, short = true)
                line(reason ?: "", st?.let { attentionColor(it.attention) } ?: Color.White, 1)
                line(footer, Color(0xFF8A8A8A), style = small.copy(fontSize = 10.sp))
            }
            Column(Modifier.weight(1.15f).fillMaxHeight()) {
                if (note != null) Text(note, style = small.copy(color = TtcAmber), maxLines = SLOT_ROWS, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                else rows.forEach { line(it) }
            }
        }
        return
    }
    // Short screens (landscape phones): smaller face and dial, tighter rows, so the whole panel fits.
    val short = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 480
    Column(
        modifier.width(160.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xB3000000)).padding(if (short) 6.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (short) 1.dp else 4.dp),
    ) {
        if (!short) Text("Driver", color = Color(0xFFB0B0B0), fontSize = 11.sp)
        if (short) {
            // Low screens: face and dial side by side, so the face gets a taller, squarer box.
            Row(Modifier.fillMaxWidth().height(76.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                face(Modifier.weight(1f).fillMaxHeight())
                Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { if (st != null) LookDial(st, Modifier.size(42.dp)) }
            }
        } else {
            face(Modifier.fillMaxWidth().height(110.dp))
            Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment = Alignment.Center) {
                if (st != null) LookDial(st, Modifier.size(64.dp))
            }
        }
        line(title, titleColor, 2, titleStyle)
        KssBar(st?.kss)
        if (note != null) {
            Text(note, style = small.copy(color = TtcAmber), minLines = SLOT_ROWS + 1, maxLines = SLOT_ROWS + 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        } else {
            line(reason ?: "", st?.let { attentionColor(it.attention) } ?: Color.White)
            rows.forEach { line(it) }
        }
        line(footer, Color(0xFF8A8A8A), style = small.copy(fontSize = 10.sp))
    }
}

private val WIDE_H = 108.dp

/**
 * The part of the cabin frame (bitmap pixels: x, y, w, h) to show in a box of aspect [slot]:
 * the face with some margin, or the whole frame when no face is found.
 */
internal fun faceWindow(face: android.graphics.RectF?, bw: Float, bh: Float, slot: Float): FloatArray {
    if (face == null || face.width() <= 0f || face.height() <= 0f) {
        return if (bw / bh > slot) floatArrayOf(0f, (bh - bw / slot) / 2, bw, bw / slot)
        else floatArrayOf((bw - bh * slot) / 2, 0f, bh * slot, bh)
    }
    val fw = face.width() * bw; val fh = face.height() * bh
    var h = maxOf(fh * FACE_MARGIN, fw * FACE_MARGIN / slot)
    var w = h * slot
    // Never cut the face: in a very wide or tall box the window may pass the frame's edge
    // (black bars there); it only shrinks when it is bigger than the frame both ways.
    val k = minOf(1f, maxOf(bw / w, bh / h))
    w *= k; h *= k
    val cx = face.centerX() * bw; val cy = face.centerY() * bh
    val x = if (w >= bw) (bw - w) / 2 else (cx - w / 2).coerceIn(0f, bw - w)
    val y = if (h >= bh) (bh - h) / 2 else (cy - h / 2).coerceIn(0f, bh - h)
    return floatArrayOf(x, y, w, h)
}

/** Window size over the face mesh's box: room for hair, chin and the facing arrow. */
private const val FACE_MARGIN = 1.6f

private const val SLOT_ROWS = 8

/**
 * Where the driver looks (head + eyes) relative to the learned road direction (the center):
 * the ring is the "off the road" limit. Mirrored like the face view: looking to your left moves
 * the dot left.
 */
@Composable
fun LookDial(st: com.dreyev.vlink.obd.DriverState, modifier: Modifier = Modifier) {
    val range = 40f
    androidx.compose.foundation.Canvas(modifier) {
        val r = size.minDimension / 2
        val c = center
        drawCircle(Color(0x33FFFFFF), r, c)
        val ring = r * (com.dreyev.vlink.obd.DriverMonitor.OFF_DEG.toFloat() / range)
        drawCircle(Color(0x994CD964), ring, c, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
        drawLine(Color(0x55FFFFFF), androidx.compose.ui.geometry.Offset(c.x - r, c.y), androidx.compose.ui.geometry.Offset(c.x + r, c.y), 1f)
        drawLine(Color(0x55FFFFFF), androidx.compose.ui.geometry.Offset(c.x, c.y - r), androidx.compose.ui.geometry.Offset(c.x, c.y + r), 1f)
        val yaw = st.yawOffDeg; val pitch = st.pitchOffDeg
        if (yaw != null && pitch != null) {
            val x = (-yaw.toFloat() / range).coerceIn(-1f, 1f) * r
            val y = (-pitch.toFloat() / range).coerceIn(-1f, 1f) * r
            drawCircle(if (st.onRoad == true) Color(0xFF4CD964) else TtcAmber, 4.dp.toPx(), androidx.compose.ui.geometry.Offset(c.x + x, c.y + y))
        }
    }
}

fun kssColor(k: Double): Color = when {
    k > com.dreyev.vlink.obd.DriverMonitor.KSS_DROWSY -> TtcRed
    k > com.dreyev.vlink.obd.DriverMonitor.KSS_TIRED -> Color(0xFFFF9800)
    else -> Color(0xFF4CD964)
}

/** Sleepiness on the Karolinska scale, 0-10: green, orange past 6, red past 8. */
@Composable
fun KssBar(kss: Double?, modifier: Modifier = Modifier, short: Boolean = false) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val name = if (short) "Sleepiness" else "Sleepiness (KSS)"
        Text(
            if (kss == null) "$name: –" else "$name: %.1f".format(kss),
            color = kss?.let { kssColor(it) } ?: Color(0xFFB0B0B0), fontSize = 11.sp, lineHeight = 13.sp, maxLines = 1,
        )
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(8.dp)) {
            val r = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
            drawRoundRect(Color(0x33FFFFFF), cornerRadius = r)
            if (kss != null) {
                val w = (kss / 10.0).coerceIn(0.0, 1.0).toFloat() * size.width
                drawRoundRect(kssColor(kss), size = androidx.compose.ui.geometry.Size(w, size.height), cornerRadius = r)
            }
            // Ticks at 6 and 8, where the colors change.
            for (k in listOf(6f, 8f)) {
                val x = size.width * k / 10f
                drawLine(Color(0x99FFFFFF), androidx.compose.ui.geometry.Offset(x, 0f), androidx.compose.ui.geometry.Offset(x, size.height), 1.dp.toPx())
            }
        }
    }
}
