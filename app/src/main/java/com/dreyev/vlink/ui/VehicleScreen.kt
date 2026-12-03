package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.EngineState
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState
import com.dreyev.vlink.obd.Vin
import java.util.Locale
import kotlin.math.abs

@Composable
fun RecordButton(recording: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(if (recording) C.red else C.redBg.copy(alpha = 0.7f))
            .border(1.dp, C.red, RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(if (recording) 2.dp else 5.dp)).background(if (recording) C.text else C.red))
        Text(if (recording) "Stop" else "Record trip", color = if (recording) C.text else C.redSoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun VehicleScreen(
    s: VehicleState, u: UnitPrefs, trail: List<Pair<Double, Double>>,
    onResetTrip: () -> Unit = {}, onResetLongTerm: () -> Unit = {},
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VinCard(s, Modifier.fillMaxWidth().padding(top = 8.dp))
        OdometerCard(s, u, Modifier.fillMaxWidth())
        StateRow(s, u)

        BatteriesCard(s, u)

        EfficiencyCard(s, u, onResetTrip, onResetLongTerm)

        GpsCard(s, u, trail)
    }
}

/** Landscape Vehicle page: identity and state on the left, batteries and GPS in the middle, efficiency on the right. */
@Composable
fun VehicleLandscape(
    s: VehicleState, u: UnitPrefs, trail: List<Pair<Double, Double>>,
    onResetTrip: () -> Unit = {}, onResetLongTerm: () -> Unit = {},
) {
    // Each column fills the page height: its last card stretches to the bottom.
    Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(0.8f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            VinCard(s, Modifier.fillMaxWidth(), compact = true)
            OdometerCard(s, u, Modifier.fillMaxWidth().weight(1f), digitW = 20.dp)
        }
        Column(Modifier.weight(1.25f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BatteriesCard(s, u, compact = true)
            GpsCard(s, u, trail, compact = true, modifier = Modifier.weight(1f))
        }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EfficiencyCard(s, u, onResetTrip, onResetLongTerm, compact = true)
            StateRow(s, u, Modifier.weight(1f), compact = true)
        }
    }
}

@Composable
private fun VinCard(s: VehicleState, modifier: Modifier, compact: Boolean = false) {
    DashCard(modifier) {
        CardHeader("VIN") { SourceBadge(s.vin, Source.OBD, "09 02") }
        Text(s.vin?.value ?: "N/A", color = if (s.vin == null) C.textFaint else C.text, fontFamily = MonoFont, fontSize = if (compact) 17.sp else 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = if (compact) 0.5.sp else 1.5.sp, maxLines = 1)
        Text(
            s.vin?.value?.let { Vin.describe(it) + " · read once on connect" } ?: "Read once on connect (most 2005+ cars)",
            color = C.textFaint, fontSize = 13.sp,
        )
        s.profileName?.let { Text("Profile: $it", color = C.textFaint, fontSize = 13.sp, maxLines = 1) }
    }
}

@Composable
private fun OdometerCard(s: VehicleState, u: UnitPrefs, modifier: Modifier, digitW: androidx.compose.ui.unit.Dp = 32.dp) {
    DashCard(modifier) {
        CardHeader("Odometer") { SourceBadge(s.odometerKm, Source.OBD, "A6") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (digitW < 30.dp) 3.dp else 4.dp)) {
            val v = s.odometerKm?.value?.let { u.distance(it) }
            // Cars report whole km or miles, so there is no tenths digit to show.
            val digits = v?.let { String.format(Locale.US, "%07d", kotlin.math.floor(it + 1e-6).toLong()) } ?: "-------"
            digits.forEach { ch ->
                Box(Modifier.size(digitW, 40.dp).clip(RoundedCornerShape(6.dp)).background(C.bg), contentAlignment = Alignment.Center) {
                    Text(ch.toString(), color = if (v == null) C.textFaint else C.text, fontFamily = MonoFont, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(u.distanceUnit, color = C.textMuted, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
        }
        if (s.odometerKm == null) Text("PID A6 is mostly on newer cars; a manufacturer PID can fill it in.", color = C.textFaint, fontSize = 12.sp)
    }
}

/** Outside temperature next to the drive state (READY on EVs, engine on ICE). */
@Composable
private fun StateRow(s: VehicleState, u: UnitPrefs, modifier: Modifier = Modifier, compact: Boolean = false) {
    // Both cards share the row's height (set by the taller one, or by the column in landscape).
    Row(if (compact) modifier else modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DashCard(Modifier.weight(1f).fillMaxHeight()) {
            // Narrow landscape column: titles only, the source tags don't fit next to them.
            CardHeader("Outside") { if (!compact) SourceBadge(s.ambientC, Source.OBD, "46") }
            Text(u.fmtTemp(s.ambientC?.value), color = if (s.ambientC == null) C.textFaint else C.text, fontFamily = NumberFont, fontSize = if (compact) 26.sp else 34.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        if (s.isEv) DashCard(Modifier.weight(1f).fillMaxHeight()) {
            CardHeader(if (compact) "State" else "Drive state") { if (!compact) SourceBadge(s.engine, Source.MFR, "READY") }
            val st = s.engine?.value
            Text(
                when (st) { EngineState.ON -> "READY"; EngineState.OFF -> "OFF"; else -> "N/A" },
                color = when (st) { EngineState.ON -> C.greenText; EngineState.OFF -> C.textDim; else -> C.textFaint },
                fontFamily = NumberFont, fontSize = if (compact) 26.sp else 30.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            )
            if (!compact) Text(
                listOfNotNull(
                    s.socPct?.value?.let { "SOC %.0f%%".format(it) },
                    s.hvPowerKw?.value?.let { "%.1f kW".format(it) },
                ).joinToString(" · ").ifEmpty { "Battery N/A" },
                color = C.textFaint, fontSize = 13.sp,
            )
        } else DashCard(Modifier.weight(1f).fillMaxHeight()) {
            CardHeader("Engine") { if (!compact) SourceBadge(s.engine, Source.OBD, "0C · 1F") }
            val st = s.engine?.value
            Text(
                when (st) { EngineState.ON -> "ON"; EngineState.OFF -> "OFF"; else -> "N/A" },
                color = when (st) { EngineState.ON -> C.greenText; EngineState.OFF -> C.textDim; else -> C.textFaint },
                fontFamily = NumberFont, fontSize = if (compact) 26.sp else 34.sp, fontWeight = FontWeight.SemiBold,
            )
            if (!compact) Text("Run time " + (s.runTimeS?.value?.let { UnitPrefs.duration(it) } ?: "N/A"), color = C.textFaint, fontSize = 13.sp)
        }
    }
}

/** Main (high-voltage) battery on EVs, plus the 12 V battery on every car. */
@Composable
private fun BatteriesCard(s: VehicleState, u: UnitPrefs, compact: Boolean = false) {
    DashCard(Modifier.fillMaxWidth()) {
        if (s.isEv) CardHeader("Batteries") { SourceBadge(s.hvVoltageV, Source.MFR, "7E4") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.isEv) {
                InnerStat(if (compact) "Main" else "Main battery", s.hvVoltageV?.value?.let { UnitPrefs.fmt(it, 0) }, "V", Modifier.weight(1f), valueSize = if (compact) 20 else 26)
                InnerStat(if (compact) "Temp" else "Main temp", s.batteryTempC?.value?.let { UnitPrefs.fmt(u.temperature(it), 0) }, u.tempUnit, Modifier.weight(1f), valueSize = if (compact) 20 else 26)
            }
            InnerStat(if (compact) "12 V" else "12 V battery", s.batteryV?.value?.let { UnitPrefs.fmt(it, 1) }, "V", Modifier.weight(1f), valueSize = if (compact) 20 else 26)
        }
        if (s.isEv) {
            val lo = s.batteryTempMinC?.value; val hi = s.batteryTempMaxC?.value
            Text(
                listOfNotNull(
                    if (lo != null && hi != null) "Cell temps ${UnitPrefs.fmt(u.temperature(lo), 0)}–${u.fmtTemp(hi)}" else null,
                    s.hvCurrentA?.value?.let { "Current ${UnitPrefs.fmt(it, 0)} A" },
                ).joinToString(" · ").ifEmpty { "Main battery data comes from the battery module (7E4)" },
                color = C.textFaint, fontSize = 13.sp,
            )
        }
    }
}

@Composable
fun GpsCard(s: VehicleState, u: UnitPrefs, trail: List<Pair<Double, Double>>, compact: Boolean = false, modifier: Modifier = Modifier) {
    val g = s.gps?.value
    DashCard(modifier.fillMaxWidth()) {
        CardHeader("GPS") {
            val detail = listOfNotNull("PHONE GNSS", g?.satellites?.let { "$it sats" }, g?.accuracyM?.let { "±${it.toInt()} m" }).joinToString(" · ")
            Badge(if (g == null) "PHONE · no fix" else detail, if (g == null) C.textFaint else C.phone, false)
        }
        // Position and track are on the Map page; this card keeps the driving numbers.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InnerStat(if (compact) "Speed" else "GPS speed", g?.speedKmh?.let { u.fmtSpeed(it, 1) }, u.speedUnit, Modifier.weight(1f), valueSize = if (compact) 20 else 26)
            InnerStat(if (compact) "Accel." else "GPS accel.", s.gpsAccelMs2?.value?.let { (if (it >= 0) "+" else "") + UnitPrefs.fmt(it / 9.80665, 2) }, "g", Modifier.weight(1f), valueSize = if (compact) 20 else 26)
            InnerStat(if (compact) "Dir." else "Heading", g?.headingDeg?.let { "${it.toInt()}° ${UnitPrefs.compass(it)}" }, "", Modifier.weight(1f), valueSize = if (compact) 20 else 26)
        }
    }
}

private fun latLon(v: Double, pos: Char, neg: Char) = String.format(Locale.US, "%.5f° %c", abs(v), if (v >= 0) pos else neg)

@Composable
private fun Kv(k: String, v: String?, modifier: Modifier) {
    Column(modifier) {
        Text(k, color = C.textMuted, fontSize = 13.sp)
        Text(v ?: "N/A", color = if (v == null) C.textFaint else C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun InnerStat(k: String, v: String?, unit: String, modifier: Modifier, valueSize: Int = 26) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(C.cardInner).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(k.uppercase(), color = C.textMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp, maxLines = 1)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(v ?: "N/A", color = if (v == null) C.textFaint else C.text, fontFamily = NumberFont, fontSize = valueSize.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            Text(unit, color = C.textMuted, fontSize = 14.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}
