package com.dreyev.vlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState

/**
 * Dynamics: how the car is being driven. Big G-force circle, steering, brakes and pedals,
 * with large numbers so they read at a glance.
 */
@Composable
fun DynamicsScreen(s: VehicleState, u: UnitPrefs, maneuverLog: ManeuverLogState? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BigGForceCard(s, 270.dp, Modifier.fillMaxWidth(), stacked = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigSteeringCard(s, 96.dp, Modifier.weight(1f))
            BrakePedalCard(s, Modifier.weight(1f))
        }
        PedalGaugesCard(s, u, 124.dp, Modifier.fillMaxWidth())
        maneuverLog?.let { ManeuverLogRow(it, u) }
    }
}

/** Phase 1 maneuver logging: is a drive log running, and the passenger's "something happened" button. */
data class ManeuverLogState(
    val active: Boolean,
    val marks: Int,
    val onMark: () -> Unit,
    val review: List<com.dreyev.vlink.data.ManeuverLogger.Reviewed> = emptyList(),
    val onObject: (Long) -> Unit = {},
    val onUndo: (Long) -> Unit = {},
    /** Current thresholds, so the details card can say what each detection needed. */
    val tuning: com.dreyev.vlink.obd.ManeuverTuning? = null,
    /** Saved camera clips by event id. */
    val clips: Map<Long, android.net.Uri> = emptyMap(),
)

@Composable
internal fun ManeuverLogRow(m: ManeuverLogState, u: UnitPrefs, stacked: Boolean = false) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val label = if (m.active) "Maneuver log recording" + (if (m.marks > 0) " · ${m.marks} marked" else "") else "Maneuver log starts when you drive faster"
    val color = if (m.active) C.textDim else C.textFaint
    val kept = m.review.filter { !it.objected }.map { it.event }
    val reviewLabel = if (m.review.isEmpty()) "Trip review" else "Review ${m.review.size} · score ${com.dreyev.vlink.obd.ManeuverTuning.smoothness(kept)}"
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = color, fontSize = 13.sp)
        // Landscape column is narrow: stack the two buttons.
        if (stacked) {
            ActionButton(reviewLabel, C.obd) { open = true }
            if (m.active) ActionButton("Passenger: mark moment", C.lowAmber, onClick = m.onMark)
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(reviewLabel, C.obd) { open = true }
            if (m.active) ActionButton("Passenger: mark moment", C.lowAmber, onClick = m.onMark)
        }
    }
    if (open) ManeuverReviewDialog(m.review, u, m.onObject, m.onUndo, m.tuning, m.clips) { open = false }
}

@Composable
fun DynamicsLandscape(s: VehicleState, u: UnitPrefs, maneuverLog: ManeuverLogState? = null) {
    // Every column fills the page height. The maneuver buttons sit in a slim column at the right
    // edge, so the G-force circle and the pedal gauges keep their full size.
    Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BigGForceCard(s, 290.dp, Modifier.weight(1.3f).fillMaxHeight(), stacked = true, fill = true)
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigSteeringCard(s, 120.dp, Modifier.fillMaxWidth().weight(1f), fill = true)
            BrakePedalCard(s, Modifier.fillMaxWidth().weight(1f), fill = true)
        }
        PedalGaugesCard(s, u, 136.dp, Modifier.weight(1f).fillMaxHeight(), vertical = true)
        maneuverLog?.let { ManeuverSideButtons(it, u, Modifier.width(88.dp).fillMaxHeight()) }
    }
}

/** Landscape: "Review" and "Mark" stacked at the right edge of the Dynamics page. */
@Composable
internal fun ManeuverSideButtons(m: ManeuverLogState, u: UnitPrefs, modifier: Modifier) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val kept = m.review.filter { !it.objected }.map { it.event }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SideButton("Review", if (m.review.isEmpty()) null else "${m.review.size} · ${com.dreyev.vlink.obd.ManeuverTuning.smoothness(kept)}", C.obd, true, Modifier.weight(1f)) { open = true }
        SideButton("Mark", if (m.active) (if (m.marks > 0) "${m.marks} marked" else null) else "not logging", C.lowAmber, m.active, Modifier.weight(1f), m.onMark)
    }
    if (open) ManeuverReviewDialog(m.review, u, m.onObject, m.onUndo, m.tuning, m.clips) { open = false }
}

@Composable
private fun SideButton(label: String, sub: String?, color: Color, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = if (enabled) color else C.textFaint
    Column(
        modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .border(1.5.dp, c, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).padding(6.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(label, color = c, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        sub?.let { Text(it, color = C.textDim, fontSize = 13.sp, maxLines = 1, textAlign = TextAlign.Center) }
    }
}

@Composable
internal fun BigValue(label: String, value: String, modifier: Modifier = Modifier, color: Color = C.text, size: Int = 24) {
    Column(modifier) {
        Text(label.uppercase(), color = C.textMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.5.sp, maxLines = 1)
        Text(value, color = if (value == "N/A") C.textFaint else color, fontSize = size.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, maxLines = 1)
    }
}

@Composable
fun BigGForceCard(s: VehicleState, circle: Dp, modifier: Modifier = Modifier, compact: Boolean = false, stacked: Boolean = false, fill: Boolean = false) {
    val lon = s.longitudinal(); val lat = s.lateral(); val v = s.vertical()
    DashCard(modifier) {
        CardHeader("G-force") {
            val src = lon?.source
            Badge(if (src == Source.MFR) "CAR ESC" else if (src == Source.PHONE) "PHONE" else "ESC › PHONE", src?.let { C.source(it) } ?: C.textFaint, false)
        }
        if (stacked) {
            // Portrait: the circle as wide as the card, the three values in a row underneath.
            if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { FrictionCircle(lat?.value, lon?.value, circle) }
            if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BigValue("Lat", UnitPrefs.signedG(lat?.value), Modifier.weight(1f), color = gColor(lat?.value), size = 26)
                BigValue("Long", UnitPrefs.signedG(lon?.value), Modifier.weight(1f), color = gColor(lon?.value), size = 26)
                BigValue("Vert", v?.value?.let { UnitPrefs.fmt(it, 2) + " g" } ?: "N/A", Modifier.weight(1f), color = C.textDim, size = 26)
            }
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            FrictionCircle(lat?.value, lon?.value, circle)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BigValue("Lateral", UnitPrefs.signedG(lat?.value), color = gColor(lat?.value))
                BigValue(if (compact) "Long." else "Longitudinal", UnitPrefs.signedG(lon?.value), color = gColor(lon?.value))
                BigValue("Vertical", v?.value?.let { UnitPrefs.fmt(it, 2) + " g" } ?: "N/A", color = C.textDim, size = 20)
            }
        }
    }
}

internal fun gColor(g: Double?): Color {
    val m = kotlin.math.abs(g ?: 0.0)
    return when { m >= 0.5 -> G_EXTREME; m >= 0.35 -> G_HARD; else -> C.text }
}

@Composable
/** [fill]: the card is stretched to a set height; center its content. */
fun BigSteeringCard(s: VehicleState, wheel: Dp, modifier: Modifier = Modifier, fill: Boolean = false) {
    DashCard(modifier) {
        CardHeader("Steering") { SourceBadge(s.steeringDeg, Source.MFR) }
        if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SteeringWheel(s.steeringDeg?.value, wheel) }
        Text(
            UnitPrefs.steering(s.steeringDeg?.value), Modifier.fillMaxWidth(), color = if (s.steeringDeg == null) C.textFaint else C.text,
            fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, textAlign = TextAlign.Center, maxLines = 1,
        )
        if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
    }
}

@Composable
fun BrakePedalCard(s: VehicleState, modifier: Modifier = Modifier, fill: Boolean = false) {
    val on = s.brakePedalOn?.value
    DashCard(
        modifier, borderColor = if (on == true) C.red else C.border, background = if (on == true) C.redBg else C.card,
    ) {
        CardHeader("Brake pedal") { SourceBadge(s.brakePedalOn, Source.MFR) }
        if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Text(
            when (on) { true -> "ON"; false -> "OFF"; null -> "N/A" }, Modifier.fillMaxWidth().padding(vertical = 10.dp),
            color = when (on) { true -> C.redSoft; false -> C.textDim; null -> C.textFaint },
            fontSize = 44.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, textAlign = TextAlign.Center,
        )
        Text(
            "Front caliper " + (s.caliperFrontKn?.value?.let { UnitPrefs.fmt(it, 1) + " kN" } ?: "N/A"),
            color = C.textDim, fontSize = 13.sp, maxLines = 1,
        )
        if (fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
    }
}

@Composable
fun PedalGaugesCard(s: VehicleState, u: UnitPrefs, size: Dp, modifier: Modifier = Modifier, vertical: Boolean = false) {
    DashCard(modifier) {
        CardHeader("Pedals") { Badge("GAS · BRAKE", C.textDim, false) }
        val gas = @Composable { Gauge(s.pedalPct?.value, size, "Gas pedal", "%", s.pedalPct?.source, s.pedalPct?.tag ?: "49") }
        val brake = @Composable {
            Gauge(
                brakePct(s, u), size, "Brake press.", u.brakePressureUnit, s.brakePressureBar?.source ?: Source.MFR,
                max = u.brakePressureMax, ticks = 8, color = C.red,
            )
        }
        if (vertical) Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly) { gas(); brake() }
        else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) { gas(); brake() }
    }
}
