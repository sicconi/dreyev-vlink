package com.dreyev.vlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import com.dreyev.vlink.obd.Corner
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.TireState
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState

/** Low-pressure threshold: 220 kPa ≈ 32 psi (Ioniq 5 placard is 36 psi cold). */
const val LOW_TIRE_KPA = 220.0
/** High-pressure threshold: 290 kPa ≈ 42 psi, above the normal rise of a hot tire. */
const val HIGH_TIRE_KPA = 290.0

enum class TireBand { UNKNOWN, LOW, OK, HIGH }

fun tireBand(kpa: Double?): TireBand = when {
    kpa == null -> TireBand.UNKNOWN
    kpa < LOW_TIRE_KPA -> TireBand.LOW
    kpa > HIGH_TIRE_KPA -> TireBand.HIGH
    else -> TireBand.OK
}

/** Green in range, red when low, yellow when high. */
fun tireColor(b: TireBand): Color = when (b) {
    TireBand.UNKNOWN -> C.textFaint
    TireBand.LOW -> C.red
    TireBand.OK -> C.green
    TireBand.HIGH -> G_HARD
}

/** Same colors for the Android Auto canvas. */
fun tireColorArgb(b: TireBand): Int = when (b) {
    TireBand.UNKNOWN -> 0xFFB5BFC9.toInt()
    TireBand.LOW -> 0xFFFF6B4A.toInt()
    TireBand.OK -> 0xFF3DDC97.toInt()
    TireBand.HIGH -> 0xFFFFC53D.toInt()
}

@Composable
fun TiresScreen(s: VehicleState, u: UnitPrefs, now: Long) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TireCard(Corner.FL, s.tires[Corner.FL], u, now)
                TireCard(Corner.RL, s.tires[Corner.RL], u, now)
            }
            CarTopView(s, Modifier.width(64.dp), 340.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TireCard(Corner.FR, s.tires[Corner.FR], u, now)
                TireCard(Corner.RR, s.tires[Corner.RR], u, now)
            }
        }
        // Brake pressure and acceleration underneath, as on the landscape Tires page.
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TpmsNote()
            BrakeCard(s, u, gaugeSize = 96.dp)
            AccelCard(s)
        }
    }
}

/** What the TPMS sensor tracker says (moved / replaced / unchanged); null on the car screen. */
val LocalTpmsNote = androidx.compose.runtime.staticCompositionLocalOf<TpmsNoteData?> { null }

/** [changed]: a sensor moved or was replaced recently, shown highlighted. */
data class TpmsNoteData(val text: String, val changed: Boolean)

@Composable
fun TpmsNote(modifier: Modifier = Modifier) {
    val n = LocalTpmsNote.current ?: return
    DashCard(modifier.fillMaxWidth(), borderColor = if (n.changed) C.mfr else C.border, radius = 14.dp, padding = 10.dp) {
        Text(if (n.changed) "TPMS SENSORS CHANGED" else "TPMS SENSORS", color = if (n.changed) C.mfr else C.textMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
        Text(n.text, color = C.text, fontSize = 15.sp)
    }
}

@Composable
/** [compact]: landscape card, stretched to fill its share of the page height. [fill]: stretch the full-size card too (tablet). */
fun TireCard(c: Corner, t: TireState?, u: UnitPrefs, now: Long, compact: Boolean = false, modifier: Modifier = Modifier, fill: Boolean = false) {
    val kpa = t?.pressureKpa?.value
    val band = tireBand(kpa)
    val alert = band == TireBand.LOW || band == TireBand.HIGH
    DashCard(modifier, borderColor = if (alert) tireColor(band) else C.border, radius = 16.dp, padding = if (compact) 10.dp else 11.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(c.label, Modifier.weight(1f))
            // LOW / HIGH tag sits in the header, where it has room (next to the big number it got squeezed).
            if (alert) Text(
                if (band == TireBand.LOW) "LOW" else "HIGH",
                Modifier.padding(end = if (compact) 6.dp else 0.dp).clip(RoundedCornerShape(4.dp)).background(tireColor(band)).padding(horizontal = 6.dp, vertical = 2.dp),
                color = C.onAmber, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
            )
            if (compact) Badge(t?.pressureKpa?.source?.name ?: "MFR", if (t?.pressureKpa == null) C.textFaint else C.mfr, false, small = true)
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                u.fmtTire(kpa), color = tireColor(band),
                fontFamily = NumberFont, fontSize = if (kpa == null) 26.sp else if (compact) 32.sp else 40.sp, fontWeight = FontWeight.SemiBold, lineHeight = if (compact) 34.sp else 44.sp,
            )
            Text(if (compact) "${u.tirePressureUnit} · ${u.fmtTemp(t?.tempC?.value)}" else u.tirePressureUnit, color = C.textDim, fontSize = if (compact) 16.sp else 13.sp, modifier = Modifier.padding(bottom = 3.dp))
        }
        if (!compact) Text("${u.fmtTemp(t?.tempC?.value)} tire temp", color = if (t?.tempC == null) C.textFaint else C.textDim, fontSize = 14.sp)
        if (t?.sensorSilent == true) Text("No signal from this sensor", color = C.mfr, fontSize = 12.sp, maxLines = 1)
        else ageText(t?.pressureKpa, now)?.let { Text("Updated $it", color = C.textFaint, fontSize = if (compact) 14.sp else 12.sp) }
        if (compact || fill) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.border))
        val kv = if (compact) 15 else 13
        RowKV("Wheel", t?.wheelSpeedKmh?.value?.let { u.fmtSpeed(it, 1) + " " + u.speedUnit } ?: "N/A", t?.wheelSpeedKmh, Source.MFR, kv)
        RowKV("Caliper", u.fmtForce(t?.caliperForceKn?.value), t?.caliperForceKn, Source.EST, kv)
        t?.sensorId?.let { RowKV("Sensor", com.dreyev.vlink.obd.TpmsSensors.hex(it.value), it, Source.MFR, kv) }
    }
}

@Composable
fun RowKV(k: String, v: String, r: Reading<*>?, fallback: Source, size: Int = 13) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(k, color = C.textMuted, fontSize = size.sp, maxLines = 1)
            Text(v, color = if (v == "N/A") C.textFaint else C.text, fontSize = size.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
        val src = r?.source ?: fallback
        if (src == Source.EST) Badge("EST", if (r == null) C.textFaint else C.est, true, small = true)
        // Other sources are the card's own (MFR): no label, so the value keeps the room.
    }
}

/** Car outline seen from above; each tire colored like its pressure (green / red low / yellow high). */
@Composable
fun CarTopView(s: VehicleState, modifier: Modifier, height: Dp) {
    val band = Corner.entries.associateWith { tireBand(s.tires[it]?.pressureKpa?.value) }
    Canvas(modifier.height(height)) {
        val k = size.height / 300f
        val ox = (size.width - 60 * k) / 2
        scale(k, k, pivot = Offset.Zero) {
            val dx = ox / k
            drawRoundRect(C.card, Offset(6f + dx, 10f), Size(48f, 280f), CornerRadius(22f))
            drawRoundRect(C.wheel, Offset(6f + dx, 10f), Size(48f, 280f), CornerRadius(22f), style = Stroke(1.5f))
            drawRoundRect(C.carBody, Offset(12f + dx, 70f), Size(36f, 46f), CornerRadius(8f))
            drawRoundRect(C.carBody, Offset(12f + dx, 200f), Size(36f, 34f), CornerRadius(8f))
            drawLine(C.tick, Offset(30f + dx, 22f), Offset(30f + dx, 40f), 2f, StrokeCap.Round)
            drawLine(C.tick, Offset(24f + dx, 30f), Offset(30f + dx, 22f), 2f, StrokeCap.Round)
            drawLine(C.tick, Offset(36f + dx, 30f), Offset(30f + dx, 22f), 2f, StrokeCap.Round)
            fun tire(x: Float, y: Float, c: Corner) = drawRoundRect(band[c]?.takeIf { it != TireBand.UNKNOWN }?.let { tireColor(it) } ?: C.tireIdle, Offset(x + dx, y), Size(7f, 40f), CornerRadius(3f))
            tire(0f, 44f, Corner.FL); tire(53f, 44f, Corner.FR); tire(0f, 216f, Corner.RL); tire(53f, 216f, Corner.RR)
        }
    }
}

@Composable
fun BrakeCard(s: VehicleState, u: UnitPrefs, modifier: Modifier = Modifier, gaugeSize: Dp) {
    DashCard(modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Gauge(
                brakePct(s, u), gaugeSize, "Brake pressure", u.brakePressureUnit, s.brakePressureBar?.source ?: Source.MFR,
                max = u.brakePressureMax, ticks = 8, color = C.red,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Brake pedal", color = C.textDim, fontSize = 14.sp)
                    val on = s.brakePedalOn?.value
                    Pill(when (on) { true -> "ON"; false -> "OFF"; null -> "N/A" }, if (on == true) C.redSoft else C.textDim, if (on == true) C.redBg else C.track, fontSize = 14.sp)
                }
                CaliperBar("Front caliper force", s.caliperFrontKn?.value, u, 1f)
                CaliperBar("Rear caliper force", s.caliperRearKn?.value, u, 0.75f)
                Text("Caliper force is estimated: pressure × piston area per corner.", color = C.textFaint, fontSize = 13.sp, lineHeight = 15.sp)
            }
        }
    }
}

@Composable
fun CaliperBar(label: String, kn: Double?, u: UnitPrefs, alpha: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = C.textMuted, fontSize = 13.sp)
            Text(u.fmtForce(kn), color = if (kn == null) C.textFaint else C.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        FillBar(kn?.let { u.force(it) / u.forceMax }, C.red.copy(alpha = alpha), Modifier.fillMaxWidth())
    }
}

@Composable
fun AccelCard(s: VehicleState, modifier: Modifier = Modifier) {
    val lon = s.longitudinal(); val lat = s.lateral(); val v = s.vertical(); val fs = s.speedDerivedLongG
    DashCard(modifier.fillMaxWidth()) {
        CardHeader("Acceleration (±1 g)") {
            Badge(
                when (lon?.source) { Source.MFR -> "CAR ESC"; Source.PHONE -> "PHONE"; else -> "CAR ESC › PHONE" },
                lon?.source?.let { C.source(it) } ?: C.textFaint, false,
            )
        }
        AxisRow("Longitudinal", lon)
        AxisRow("Lateral", lat)
        AxisRow("Vertical Δ1g", v?.let { Reading(it.value - 1.0, it.source, it.tag, it.timeMs) })
        AxisRow("From speed", fs)
        Text(
            "Car sensors when the make profile supports them, else phone. Vertical is phone only. “From speed” = change in OBD speed (EST).",
            color = C.textFaint, fontSize = 13.sp, lineHeight = 15.sp,
        )
    }
}

@Composable
fun AxisRow(name: String, r: Reading<Double>?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(96.dp), color = C.textDim, fontSize = 14.sp, maxLines = 1)
        AxisBar(r?.value, Modifier.weight(1f), if (r?.source == Source.EST) C.est else C.phone)
        Text(UnitPrefs.signedG(r?.value), Modifier.width(62.dp), color = if (r == null) C.textFaint else C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

