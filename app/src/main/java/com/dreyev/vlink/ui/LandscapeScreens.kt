package com.dreyev.vlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.Corner
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState
import java.util.Locale

/** Status chips shown in the landscape header: brake, turn signals, belts. */
@Composable
fun LandscapeStatus(s: VehicleState) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        EnginePill(s)
        val on = s.brakePedalOn?.value
        Pill("BRAKE " + when (on) { true -> "ON"; false -> "OFF"; null -> "N/A" }, if (on == true) C.redSoft else C.textMuted, if (on == true) C.redBg else C.track)
        TurnArrow(true, s.turnLeft?.value)
        TurnArrow(false, s.turnRight?.value)
        SeatbeltIcon(s.beltDriver?.value, false, 22.dp)
        SeatbeltIcon(s.beltPassenger?.value, true, 22.dp)
    }
}

@Composable
fun DriveLandscape(s: VehicleState, u: UnitPrefs, onResetTrip: (() -> Unit)? = null, onResetLongTerm: (() -> Unit)? = null) {
    // Full width: pedal bars, speed and power large, then the battery group (SOC with one-line
    // tiles, efficiency underneath) taking the rest of the width.
    // G-force, steering and brakes have their own Dynamics page; tires and odometer theirs.
    Row(Modifier.fillMaxSize().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        // Pedals and gauges, with the average speed check right under them (speed things together).
        Column(Modifier.width(androidx.compose.foundation.layout.IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.height(230.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PedalBar("GAS", s.pedalPct?.value?.div(100), s.pedalPct?.value?.let { "${it.toInt()}%" }, C.obd, s.pedalPct, Source.OBD)
                    val b = brakePct(s, u)
                    PedalBar("BRAKE", b?.div(u.brakePressureMax), b?.let { "${it.toInt()} ${u.brakePressureUnit}" }, C.red, s.brakePressureBar, Source.MFR)
                }
                if (s.isEv) {
                    EvSpeedGauge(s, u, 214.dp)
                    PowerGauge(s, 214.dp)
                } else HeroGauge(s, u, 260.dp)
            }
            LocalDriveExtra.current?.invoke()
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LoadOrSocGauge(s, 96.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (s.isEv) MiniTile("Batt. temp", s.batteryTempC?.value?.let { u.fmtTemp(it) } ?: "N/A", s.batteryTempC, Source.MFR, Modifier.fillMaxWidth(), inline = true)
                    MiniTile("12 V", s.batteryV?.value?.let { UnitPrefs.fmt(it, 1) + " V" } ?: "N/A", s.batteryV, Source.OBD, Modifier.fillMaxWidth(), valueColor = twelveVoltColor(s.batteryV?.value), inline = true)
                    MiniTile("Outside", u.fmtTemp(s.ambientC?.value), s.ambientC, Source.OBD, Modifier.fillMaxWidth(), inline = true)
                }
            }
            EfficiencyStrip(s, u, Modifier.fillMaxWidth(), onResetTrip, onResetLongTerm)
        }
    }
}

@Composable
private fun SmallKv(k: String, v: String) {
    Column {
        Text(k, color = C.textMuted, fontSize = 12.sp)
        Text(v, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun PedalBar(label: String, fraction: Double?, value: String?, color: androidx.compose.ui.graphics.Color, r: Reading<*>?, fb: Source) {
    Column(Modifier.width(44.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value ?: "N/A", color = if (value == null) C.textFaint else C.text, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        VerticalBar(fraction, color, Modifier.width(26.dp).weight(1f))
        Text(label, color = C.textDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        SrcText(r, fb)
    }
}

@Composable
private fun StripCell(title: String, r: Reading<*>?, fb: Source, modifier: Modifier, content: @Composable () -> Unit) {
    DashCard(modifier, radius = 12.dp, padding = 9.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SectionLabel(title)
            SrcText(r, fb)
        }
        content()
    }
}

@Composable
private fun StripValue(v: String, mono: Boolean = false) {
    Text(v, color = if (v == "N/A" || v == "No fix") C.textFaint else C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, fontFamily = if (mono) MonoFont else NumberFont)
}

@Composable
fun TiresLandscape(s: VehicleState, u: UnitPrefs, now: Long) {
    // Both halves fill the page height, so the tire cards line up with the cards on the right.
    Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.weight(1f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TireCard(Corner.FL, s.tires[Corner.FL], u, now, compact = true, modifier = Modifier.fillMaxWidth().weight(1f))
                TireCard(Corner.RL, s.tires[Corner.RL], u, now, compact = true, modifier = Modifier.fillMaxWidth().weight(1f))
            }
            CarTopView(s, Modifier.width(48.dp), 260.dp)
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TireCard(Corner.FR, s.tires[Corner.FR], u, now, compact = true, modifier = Modifier.fillMaxWidth().weight(1f))
                TireCard(Corner.RR, s.tires[Corner.RR], u, now, compact = true, modifier = Modifier.fillMaxWidth().weight(1f))
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TpmsNote()
            BrakeCard(s, u, gaugeSize = 104.dp)
            AccelCard(s, Modifier.weight(1f))
        }
    }
}
