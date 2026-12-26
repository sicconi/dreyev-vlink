package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.BuildConfig
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState
import com.dreyev.vlink.sensors.PhoneLocation
import com.google.android.gms.maps.CameraUpdateFactory
import androidx.compose.ui.graphics.toArgb
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.google.maps.android.compose.CameraMoveStartedReason
import com.google.maps.android.compose.CameraPositionState
import com.google.maps.android.compose.MapType
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalContext
import com.google.maps.android.compose.Circle
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState

/** Screenshot tests set this: layoutlib can't run Google Play services, so they get the drawn trace. */
object MapsSwitch { @Volatile var offline = false }

/** True when a real Google map can be shown (a key was built in, and not in a screenshot test). */
@Composable
fun mapsAvailable(): Boolean = BuildConfig.HAS_MAPS_KEY && !MapsSwitch.offline && !LocalInspectionMode.current

/**
 * Google map with the vehicle's trace. [follow] keeps the car centered (and heading-up when
 * moving); otherwise the user can pan and zoom freely. Falls back to the offline trail drawing
 * when no Maps key is built in.
 */
/** A detected maneuver shown on the map: colored like its chip; tap it for type and time. */
data class MapPin(val id: Long, val lat: Double, val lon: Double, val color: androidx.compose.ui.graphics.Color, val title: String, val snippet: String, val faded: Boolean = false)

/** Where a map opens: at the car, else about where the phone is, else the whole country; never at 0,0. */
private fun startPosition(last: LatLng?, rough: Pair<Double, Double>?, zoom: Float): CameraPosition = when {
    last != null -> CameraPosition.fromLatLngZoom(last, zoom)
    rough != null -> CameraPosition.fromLatLngZoom(LatLng(rough.first, rough.second), ROUGH_ZOOM)
    else -> CameraPosition.fromLatLngZoom(LatLng(39.8, -98.6), 3.5f)
}
private const val ROUGH_ZOOM = 14f

@Composable
fun TraceMap(
    trail: List<Pair<Double, Double>>,
    headingDeg: Double?,
    modifier: Modifier = Modifier,
    follow: Boolean = true,
    zoom: Float = 16f,
    interactive: Boolean = true,
    noticeTop: Dp = 8.dp,
    satellite: Boolean = false,
    camera: CameraPositionState? = null,
    onUserMove: () -> Unit = {},
    pins: List<MapPin> = emptyList(),
    /** Set: tapping a pin calls this instead of showing the map's own bubble. */
    onPinClick: ((Long) -> Unit)? = null,
    /** True while the "Map did not load" box is up, so the page can keep its buttons off it. */
    onProblem: (Boolean) -> Unit = {},
    /** About where the phone is, shown until the first GPS fix. */
    rough: Pair<Double, Double>? = null,
) {
    if (!mapsAvailable()) {
        Box(modifier.background(C.cardInner)) {
            TrailView(trail, Modifier.fillMaxSize())
            if (!BuildConfig.HAS_MAPS_KEY && !MapsSwitch.offline && !LocalInspectionMode.current) {
                Text("Map needs a Google Maps key (see README)", Modifier.align(Alignment.TopCenter).padding(top = noticeTop, start = 8.dp, end = 8.dp), color = C.textFaint, fontSize = 10.sp)
            }
        }
        return
    }
    val last = trail.lastOrNull()?.let { LatLng(it.first, it.second) }
    val own = rememberCameraPositionState { position = startPosition(last, rough, zoom) }
    val camera = camera ?: own
    // Opened before the position was known: jump there as soon as it is. A plain move, not the
    // follow animation below, which any other map movement cancels for good while parked.
    val placed = rememberSaveable { mutableStateOf(0) }   // 0 = nowhere yet, 1 = roughly, 2 = GPS
    LaunchedEffect(camera, last != null, rough) {
        if (last != null) {
            if (placed.value < 2 && (follow || camera.position.zoom < 5f)) camera.position = CameraPosition.fromLatLngZoom(last, zoom)
            placed.value = 2
        } else if (rough != null && placed.value == 0) {
            if (camera.position.zoom < 5f) camera.position = startPosition(null, rough, zoom)
            placed.value = 1
        }
    }
    val dark = C.isDark
    val style = remember(dark, satellite) { if (dark && !satellite) MapStyleOptions(DARK_MAP_STYLE) else null }
    // A map that never finishes loading is almost always Google refusing the key for this
    // install's package + signing fingerprint. After a while, say so on screen with the details.
    var loaded by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        delay(12_000)
        if (!loaded) {
            val text = withContext(Dispatchers.IO) {
                val errs = com.dreyev.vlink.data.MapDiagnostics.mapsErrors()
                "Map did not load.\n" + com.dreyev.vlink.data.MapDiagnostics.summary(ctx) +
                    (if (errs.isEmpty()) "\nNo Maps error in the log." else "\n" + errs.joinToString("\n"))
            }
            com.dreyev.vlink.data.AppLog.event("maps: $text")
            problem = text
        }
    }
    LaunchedEffect(problem != null) { onProblem(problem != null) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val tapPx = with(density) { 36.dp.toPx() }.toDouble()
    val pinHeadPx = with(density) { 20.dp.toPx() }.toDouble()
    Box(modifier) {
    GoogleMap(
        modifier = Modifier.fillMaxSize(),
        onMapLoaded = { loaded = true; problem = null },
        // Pins are small targets for a finger: a tap near one (within ~36 dp) opens it too.
        onMapClick = { tap ->
            if (onPinClick != null && pins.isNotEmpty()) {
                val proj = camera.projection
                if (proj != null) {
                    val tp = proj.toScreenLocation(tap)
                    val near = pins.map { p -> p to proj.toScreenLocation(LatLng(p.lat, p.lon)) }
                        // The default pin's head sits ~20 dp above its point.
                        .map { (p, pt) -> p to kotlin.math.hypot((pt.x - tp.x).toDouble(), (pt.y - pinHeadPx - tp.y).toDouble()) }
                        .minByOrNull { it.second }
                    if (near != null && near.second <= tapPx) onPinClick(near.first.id)
                }
            }
        },
        cameraPositionState = camera,
        properties = MapProperties(mapStyleOptions = style, isBuildingEnabled = false, isTrafficEnabled = false, mapType = if (satellite) MapType.HYBRID else MapType.NORMAL),
        uiSettings = MapUiSettings(
            // The map's own compass sits top-left, under the speed boxes; the Map tab draws its own.
            compassEnabled = false, zoomControlsEnabled = false, mapToolbarEnabled = false, myLocationButtonEnabled = false,
            scrollGesturesEnabled = interactive, zoomGesturesEnabled = interactive, rotationGesturesEnabled = interactive, tiltGesturesEnabled = false,
        ),
    ) {
        if (trail.size >= 2) {
            Polyline(points = trail.map { LatLng(it.first, it.second) }, color = C.obd, width = 10f)
        }
        for (p in pins) {
            val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(p.color.toArgb(), it) }
            com.google.maps.android.compose.Marker(
                state = com.google.maps.android.compose.rememberMarkerState(key = p.id.toString(), position = LatLng(p.lat, p.lon)),
                title = p.title, snippet = p.snippet, alpha = if (p.faded) 0.35f else 1f,
                icon = com.google.android.gms.maps.model.BitmapDescriptorFactory.defaultMarker(hsv[0]),
                onClick = { if (onPinClick != null) { onPinClick(p.id); true } else false },
            )
        }
        if (last != null) {
            Circle(center = last, radius = 6.0, fillColor = C.obd, strokeColor = C.card, strokeWidth = 4f)
        }
    }
    problem?.let { msg ->
        // Selectable, so the fingerprints can be copied into Google Cloud.
        Box(Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(10.dp)).background(C.card).padding(12.dp)) {
            androidx.compose.foundation.text.selection.SelectionContainer { Text(msg, color = C.text, fontSize = 13.sp) }
        }
    }
    }
    // Any pan, pinch or twist by the driver stops following, so the map stays where they put it.
    LaunchedEffect(camera.isMoving) {
        if (camera.isMoving && camera.cameraMoveStartedReason == CameraMoveStartedReason.GESTURE) onUserMove()
    }
    LaunchedEffect(last, follow, headingDeg) {
        if (follow && last != null) {
            val pos = CameraPosition.Builder().target(last).zoom(if (camera.position.zoom < 5f) zoom else camera.position.zoom)
                .bearing((headingDeg ?: 0.0).toFloat()).build()
            camera.animate(CameraUpdateFactory.newCameraPosition(pos), 600)
        }
    }
}

/** Fourth tab: full-screen map with the trace, a follow toggle, distance and speed. */
@Composable
fun MapScreen(
    s: VehicleState, u: UnitPrefs, trail: List<Pair<Double, Double>>,
    satelliteSetting: Boolean? = null, onSatelliteChange: (Boolean) -> Unit = {},
    pins: List<MapPin> = emptyList(),
    onPinClick: ((Long) -> Unit)? = null,
    rough: Pair<Double, Double>? = null,
    /** The live map's buttons (tests show them without a map). */
    controls: Boolean = mapsAvailable(),
    onClear: () -> Unit,
) {
    var follow by rememberSaveable { mutableStateOf(true) }
    // Saved in settings when the caller provides it (the app does), so it survives tabs and restarts.
    var localSatellite by rememberSaveable { mutableStateOf(false) }
    val satellite = satelliteSetting ?: localSatellite
    val moving = (s.gps?.value?.speedKmh ?: 0.0) > 5.0
    val last = trail.lastOrNull()?.let { LatLng(it.first, it.second) }
    val camera = rememberCameraPositionState { position = startPosition(last, rough, 16.5f) }
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        TraceMap(
            trail, if (moving) s.gps?.value?.headingDeg else null, Modifier.fillMaxSize(), follow = follow, zoom = 16.5f, noticeTop = 84.dp,
            satellite = satellite, camera = camera, onUserMove = { follow = false }, pins = pins, onPinClick = onPinClick,
            onProblem = { problem = it }, rough = rough,
        )
        // Top left: large speed, distance, power and GPS quality, readable while driving.
        // Always stacked down the left edge, so the middle of the map (the trace) stays clear.
        // Landscape is short, so the chips are a little tighter there.
        val g = s.gps?.value
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tight = maxWidth > maxHeight
            // On a very short screen four boxes would reach the Map/Satellite button: GPS goes beside Speed.
            val gpsBeside = tight && s.isEv && controls && maxHeight < 308.dp
            val gpsChip = @Composable { MapChip("GPS", g?.let { "±${it.accuracyM?.toInt() ?: "?"} m · ${it.satellites ?: "?"} sats" } ?: "No fix", if (g == null) C.textDim else C.phone, small = true, tight = tight) }
            Column(Modifier.align(Alignment.TopStart).padding(if (tight) 8.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MapChip("Speed", (s.speedKmh?.value ?: g?.speedKmh)?.let { u.fmtSpeed(it) + " " + u.speedUnit } ?: "N/A", tight = tight)
                    if (gpsBeside) gpsChip()
                }
                MapChip("Dist.", u.fmtDistance(PhoneLocation.lengthM(trail) / 1000.0) + " " + u.distanceUnit, tight = tight)
                if (s.isEv) MapChip("Power", s.hvPowerKw?.value?.let { String.format(java.util.Locale.US, "%.0f kW", it) } ?: "N/A", powerColor(s.hvPowerKw?.value), tight = tight)
                if (!gpsBeside) gpsChip()
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > maxHeight
            if (controls) Column(
                // Sideways the map is short: the zoom buttons start at the top there.
                Modifier.align(if (wide) Alignment.TopEnd else Alignment.CenterEnd).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End,
            ) {
                // Compass: always visible, needle points north; tap to turn north up again.
                CompassButton(camera.position.bearing) {
                    scope.launch {
                        val p = camera.position
                        camera.animate(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(p).bearing(0f).tilt(0f).build()), 300)
                    }
                }
                RoundMapButton("+", "Zoom in") { scope.launch { camera.animate(CameraUpdateFactory.zoomIn(), 250) } }
                RoundMapButton("−", "Zoom out") { scope.launch { camera.animate(CameraUpdateFactory.zoomOut(), 250) } }
            }
            if (!problem) {
                val followButton = @Composable { MapButton(if (follow) "Following" else "Follow car", if (follow) C.obd else C.textDim) { follow = !follow } }
                val clearButton = @Composable { MapButton("Clear trace", C.textDim, onClear) }
                val corner = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                if (wide) Row(corner, horizontalArrangement = Arrangement.spacedBy(8.dp)) { followButton(); clearButton() }
                else Column(corner, verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End) { followButton(); clearButton() }

                val waiting = @Composable { m: Modifier ->
                    if (s.gps == null) Text("Waiting for GPS fix…", m.clip(RoundedCornerShape(8.dp)).background(C.card.copy(alpha = 0.9f)).padding(8.dp), color = C.textDim, fontSize = 12.sp)
                }
                // Lower left, just above Google's logo, which has to stay visible.
                Column(
                    Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = if (controls) 36.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!wide) waiting(Modifier)
                    if (controls) MapButton(if (satellite) "Map" else "Satellite", C.textDim) { if (satelliteSetting != null) onSatelliteChange(!satellite) else localSatellite = !localSatellite }
                }
                if (wide) waiting(Modifier.align(Alignment.BottomCenter).padding(12.dp))
            }
        }
    }
}

@Composable
private fun CompassButton(bearing: Float, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).background(C.card.copy(alpha = 0.95f)).border(1.dp, C.border, RoundedCornerShape(24.dp))
            .semantics { contentDescription = "Compass, tap for north up" }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val north = C.red
        val south = C.textDim
        androidx.compose.foundation.Canvas(Modifier.size(32.dp)) {
            val cx = size.width / 2; val cy = size.height / 2; val r = size.minDimension / 2
            rotate(-bearing, androidx.compose.ui.geometry.Offset(cx, cy)) {
                val w = r * 0.32f
                drawPath(androidx.compose.ui.graphics.Path().apply { moveTo(cx, cy - r); lineTo(cx + w, cy); lineTo(cx - w, cy); close() }, north)
                drawPath(androidx.compose.ui.graphics.Path().apply { moveTo(cx, cy + r); lineTo(cx + w, cy); lineTo(cx - w, cy); close() }, south)
            }
        }
    }
}

@Composable
private fun RoundMapButton(label: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).background(C.card.copy(alpha = 0.95f)).border(1.dp, C.border, RoundedCornerShape(24.dp))
            .semantics { contentDescription = description }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = C.text, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun MapChip(label: String, value: String, color: androidx.compose.ui.graphics.Color = C.text, small: Boolean = false, tight: Boolean = false) {
    Column(Modifier.clip(RoundedCornerShape(14.dp)).background(C.card.copy(alpha = 0.92f)).border(1.dp, C.border, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = if (tight) 3.dp else 6.dp)) {
        Text(label.uppercase(), color = C.textFaint, fontSize = if (tight) 13.sp else 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp, lineHeight = if (tight) 15.sp else 18.sp)
        val big = if (tight) 26 else 30; val sm = if (tight) 18 else 22
        Text(value, color = color, fontSize = (if (small) sm else big).sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, maxLines = 1, lineHeight = (if (small) sm + 4 else big + 4).sp)
    }
}

@Composable
private fun MapButton(label: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(C.card.copy(alpha = 0.95f)).border(1.dp, color, RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
}

/** Night map style matching the dashboard (Google's "night" palette, simplified). */
const val DARK_MAP_STYLE = """[
  {"elementType":"geometry","stylers":[{"color":"#0e1217"}]},
  {"elementType":"labels.text.fill","stylers":[{"color":"#8c99a6"}]},
  {"elementType":"labels.text.stroke","stylers":[{"color":"#0b0e12"}]},
  {"featureType":"poi","stylers":[{"visibility":"off"}]},
  {"featureType":"transit","stylers":[{"visibility":"off"}]},
  {"featureType":"road","elementType":"geometry","stylers":[{"color":"#232c37"}]},
  {"featureType":"road","elementType":"geometry.stroke","stylers":[{"color":"#141a21"}]},
  {"featureType":"road.highway","elementType":"geometry","stylers":[{"color":"#2f3b48"}]},
  {"featureType":"road","elementType":"labels.icon","stylers":[{"visibility":"off"}]},
  {"featureType":"water","elementType":"geometry","stylers":[{"color":"#0a1a24"}]},
  {"featureType":"landscape.natural","elementType":"geometry","stylers":[{"color":"#10151b"}]},
  {"featureType":"administrative","elementType":"geometry","stylers":[{"color":"#2a3440"}]}
]"""
