package com.dreyev.vlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.Efficiency
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState

/** Blue used for regen / coasting on the efficiency bar. */
val EFF_REGEN = Color(0xFF4FB3FF)

/** Bar color for an efficiency value (km per kWh or km per L; higher is better). */
fun efficiencyColor(e: Efficiency, v: Double?): Color {
    if (v == null) return C.textFaint
    return if (e.electric) when {
        v >= 6.44 -> C.green          // ≥ 4 mi/kWh, ≤ 15.5 kWh/100 km
        v >= 4.02 -> G_HARD           // ≥ 2.5 mi/kWh, ≤ 25 kWh/100 km
        else -> C.red
    } else {
        // Every engine is different, so fuel colors compare with your own long-term (or trip) average.
        val ref = e.lifetime ?: e.trip ?: return C.obd
        when {
            v >= ref -> C.green
            v >= ref * 0.85 -> G_HARD
            else -> C.red
        }
    }
}

/** Same as [efficiencyColor] with the dark palette, for the Android Auto canvas (no Compose theme there). */
fun efficiencyColorArgb(e: Efficiency, v: Double?): Int {
    if (v == null) return 0xFFB5BFC9.toInt()
    val green = 0xFF3DDC97.toInt(); val red = 0xFFFF6B4A.toInt(); val amber = G_HARD.toArgb()
    return if (e.electric) when { v >= 6.44 -> green; v >= 4.02 -> amber; else -> red }
    else {
        val ref = e.lifetime ?: e.trip ?: return 0xFF4CC9F0.toInt()
        when { v >= ref -> green; v >= ref * 0.85 -> amber; else -> red }
    }
}

/** Full scale of the bar, in km per kWh / km per L. */
private fun barMax(e: Efficiency): Double =
    if (e.electric) 10.0 else maxOf(20.0, (e.lifetime ?: e.trip ?: 10.0) * 2.0)

internal fun instantText(e: Efficiency?, u: UnitPrefs): Pair<String, Color> = when {
    e == null -> "N/A" to C.textFaint
    e.charging -> "CHARGING" to C.green
    e.recovering -> (if (e.electric) "REGEN" else "COAST") to EFF_REGEN
    e.instant == null -> "—" to C.textDim
    else -> u.fmtEfficiency(e.instant, e.electric) to efficiencyColor(e, e.instant)
}

/**
 * Horizontal bar: fill = instant efficiency (longer is better, whatever the units), white tick =
 * trip average, grey tick = long-term average.
 */
@Composable
fun EfficiencyBar(e: Efficiency?, modifier: Modifier = Modifier, height: Dp = 10.dp) {
    val track = C.cardInner
    val tripColor = C.text
    val lifeColor = C.textMuted
    Canvas(modifier.fillMaxWidth().height(height + 8.dp)) {
        val h = height.toPx()
        val top = 4.dp.toPx()
        val r = CornerRadius(h / 2, h / 2)
        drawRoundRect(track, Offset(0f, top), Size(size.width, h), r)
        if (e == null) return@Canvas
        val max = barMax(e)
        fun x(v: Double) = (v / max).coerceIn(0.0, 1.0).toFloat() * size.width
        when {
            e.recovering -> drawRoundRect(EFF_REGEN, Offset(0f, top), Size(size.width * 0.12f, h), r)
            e.instant != null -> drawRoundRect(efficiencyColor(e, e.instant), Offset(0f, top), Size(maxOf(h, x(e.instant!!)), h), r)
        }
        fun marker(v: Double?, color: Color) {
            v ?: return
            val cx = x(v); val w = 5.dp.toPx()
            drawPath(Path().apply { moveTo(cx - w, 0f); lineTo(cx + w, 0f); lineTo(cx, top + h * 0.5f); close() }, color)
            drawPath(Path().apply { moveTo(cx - w, size.height); lineTo(cx + w, size.height); lineTo(cx, top + h * 0.5f); close() }, color)
        }
        marker(e.lifetime, lifeColor)
        marker(e.trip, tripColor)
    }
}

/** "EFFICIENCY · mi/kWh": the unit keeps its own case (KWH/100 KM reads badly). */
@Composable
internal fun EffTitle(unit: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionLabel("Efficiency")
        Text(" · $unit", color = C.textDim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun EffStat(label: String, value: String, modifier: Modifier = Modifier, color: Color = C.text, big: Boolean = false, sub: String? = null) {
    Column(modifier) {
        Text(label.uppercase(), color = C.textMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp, maxLines = 1)
        // Words (REGEN, COAST) are wider than numbers, so they get a smaller size and never wrap.
        val word = value.any { it.isLetter() } && value != "N/A"
        Text(
            value, color = if (value == "N/A") C.textFaint else color,
            fontSize = if (big) (if (word) (if (value.length > 6) 19.sp else 26.sp) else 34.sp) else 24.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont,
            maxLines = 1, softWrap = false, lineHeight = if (big) 38.sp else 28.sp,
        )
        // Distance the trip / long-term value covers.
        sub?.let { Text(it, color = C.textDim, fontSize = 13.sp, maxLines = 1, softWrap = false) }
    }
}

/** Compact efficiency card for the Drive page: instant (big, colored), trip and long-term. */
@Composable
fun EfficiencyStrip(
    s: VehicleState, u: UnitPrefs, modifier: Modifier = Modifier,
    onResetTrip: (() -> Unit)? = null, onResetLongTerm: (() -> Unit)? = null,
) {
    val e = s.efficiency
    val electric = e?.electric ?: s.isEv
    DashCard(modifier, radius = 14.dp, padding = 10.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            EffTitle(u.efficiencyUnit(electric))
            Text(if (e?.estimated == true) "EST" else if (electric) "MFR" else "OBD", color = C.source(if (e?.estimated == true) com.dreyev.vlink.obd.Source.EST else if (electric) com.dreyev.vlink.obd.Source.MFR else com.dreyev.vlink.obd.Source.OBD), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val (txt, col) = instantText(e, u)
            EffStat("Now", txt, Modifier.weight(1.05f), col, big = true)
            EffStat("Trip", u.fmtEfficiency(e?.trip, electric), Modifier.weight(0.85f), sub = "${u.fmtDistance(e?.tripKm ?: 0.0)} ${u.distanceUnit}")
            EffStat("Long-term", u.fmtEfficiency(e?.lifetime, electric), Modifier.weight(1.1f), C.textDim, sub = "${u.fmtOdometer(e?.lifetimeKm ?: 0.0)} ${u.distanceUnit}")
        }
        EfficiencyBar(e, height = 8.dp)
        if (onResetTrip != null && onResetLongTerm != null) ResetButtons(onResetTrip, onResetLongTerm, compact = true)
    }
}

/** "Reset trip" right away; "Reset long-term" asks first, since it can't be undone. */
@Composable
internal fun ResetButtons(onResetTrip: () -> Unit, onResetLongTerm: () -> Unit, compact: Boolean = false) {
    var confirm by remember { mutableStateOf(false) }
    val h = if (compact) 40.dp else 48.dp
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onResetTrip, Modifier.weight(1f).height(h), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
            Text("Reset trip", color = C.text, fontSize = if (compact) 14.sp else 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        OutlinedButton({ confirm = true }, Modifier.weight(1f).height(h), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
            Text("Reset long-term", color = C.text, fontSize = if (compact) 14.sp else 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Reset long-term average?") },
        text = { Text("This clears the efficiency average kept across all your trips. It can't be undone.") },
        confirmButton = { TextButton({ confirm = false; onResetLongTerm() }) { Text("Reset") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
    )
}

/** Full card for Vehicle & GPS, with distances and the reset buttons. */
@Composable
fun EfficiencyCard(s: VehicleState, u: UnitPrefs, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit, compact: Boolean = false) {
    val e = s.efficiency
    val electric = e?.electric ?: s.isEv
    DashCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            EffTitle(u.efficiencyUnit(electric))
            Badge(if (e?.estimated == true) (if (compact) "EST" else "EST · from air flow") else if (electric) (if (compact) "MFR" else "MFR · battery power") else (if (compact) "OBD" else "OBD · fuel rate"), C.textDim, false)
        }
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val (txt, col) = instantText(e, u)
            EffStat("Now", txt, Modifier.weight(1.05f), col, big = true)
            EffStat("Trip", u.fmtEfficiency(e?.trip, electric), Modifier.weight(0.85f), sub = "${u.fmtDistance(e?.tripKm ?: 0.0)} ${u.distanceUnit}")
            EffStat("Long-term", u.fmtEfficiency(e?.lifetime, electric), Modifier.weight(1.1f), C.textDim, sub = "${u.fmtOdometer(e?.lifetimeKm ?: 0.0)} ${u.distanceUnit}")
        }
        EfficiencyBar(e)
        if (!compact) Text("A new trip starts after the car is off for 10 minutes.", color = C.textFaint, fontSize = 12.sp)
        ResetButtons(onResetTrip, onResetLongTerm, compact = compact)
    }
}
