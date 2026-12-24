package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.Corner
import com.dreyev.vlink.obd.EngineState
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState
import com.dreyev.vlink.obd.Vin
import java.util.Locale

/*
 * Large layouts for tablets (Drive, Dynamics, Tires, Vehicle). The phone pages keep their own
 * composables: those have a fixed natural height, which left half of a tablet screen empty.
 * Here every page is drawn at a "design size" scaled up to the window, and gauges and cards take
 * whatever height is left, so nothing depends on one tablet model.
 */

/** A window at least 600 dp in both directions (Android's usual tablet limit). Split screen on a tablet stays on the phone layout. */
@Composable
fun isTabletWindow(): Boolean = LocalConfiguration.current.let { minOf(it.screenWidthDp, it.screenHeightDp) >= 600 }

@Composable
fun TabletLandscapePage(
    tab: Tab, s: VehicleState, u: UnitPrefs, now: Long,
    onResetTrip: () -> Unit, onResetLongTerm: () -> Unit, maneuverLog: ManeuverLogState?,
) = when (tab) {
    Tab.DYNAMICS -> TabletFrame(1000.dp, 500.dp, side = 8.dp) { DynamicsTabletLandscape(s, u, maneuverLog) }
    Tab.TIRES -> TabletFrame(900.dp, 450.dp) { TiresTabletLandscape(s, u, now) }
    Tab.VEHICLE -> TabletFrame(940.dp, 460.dp) { VehicleTabletLandscape(s, u, onResetTrip, onResetLongTerm) }
    else -> TabletFrame(960.dp, 470.dp) { DriveTabletLandscape(s, u, now, onResetTrip, onResetLongTerm) }
}

@Composable
fun TabletPortraitPage(
    tab: Tab, s: VehicleState, u: UnitPrefs, now: Long,
    onResetTrip: () -> Unit, onResetLongTerm: () -> Unit, maneuverLog: ManeuverLogState?,
) = when (tab) {
    Tab.DYNAMICS -> TabletFrame(520.dp, 720.dp) { DynamicsTabletPortrait(s, u, maneuverLog) }
    Tab.TIRES -> TabletFrame(520.dp, 810.dp) { TiresTabletPortrait(s, u, now) }
    Tab.VEHICLE -> TabletFrame(540.dp, 760.dp) { VehicleTabletPortrait(s, u, onResetTrip, onResetLongTerm) }
    else -> TabletFrame(520.dp, 800.dp) { DriveTabletPortrait(s, u, now, onResetTrip, onResetLongTerm) }
}

/**
 * Scales dp and sp so that at least [designW] × [designH] fits the area exactly; the longer side
 * gets the extra room. The system font size is ignored, as on the car screen: everything is
 * enlarged already, and a second enlargement would push cards off the page.
 */
@Composable
private fun TabletFrame(designW: Dp, designH: Dp, side: Dp = 14.dp, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val k = minOf(maxWidth / designW, maxHeight / designH)
        CompositionLocalProvider(
            LocalDensity provides Density(LocalDensity.current.density * k, 1f),
            // The theme's fixed 24 sp line height would cut the large numbers.
            LocalTextStyle provides LocalTextStyle.current.copy(lineHeight = TextUnit.Unspecified),
        ) { Box(Modifier.fillMaxSize().padding(start = side, end = side, top = 2.dp, bottom = 10.dp)) { content() } }
    }
}

/** Largest gauge that fits the area; [below] is the room its label, source tag (and legend) need under the arc. */
@Composable
private fun FitGauge(modifier: Modifier, below: Dp = 36.dp, content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        content(minOf(maxWidth, (maxHeight - below) / 0.88f).coerceAtLeast(40.dp))
    }
}

/** Largest square that fits (friction circle, steering wheel). */
@Composable
private fun FitSquare(modifier: Modifier, content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) { content(minOf(maxWidth, maxHeight).coerceAtLeast(40.dp)) }
}

private val POWER_BELOW = 54.dp

// ---------- Drive ----------

@Composable
private fun DriveTabletLandscape(s: VehicleState, u: UnitPrefs, now: Long, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Gauges take all the height the cards underneath leave.
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { PedalBars(s, u) }
            if (s.isEv) {
                FitGauge(Modifier.weight(1f).fillMaxHeight(), POWER_BELOW) { EvSpeedGauge(s, u, it) }
                FitGauge(Modifier.weight(1f).fillMaxHeight(), POWER_BELOW) { PowerGauge(s, it, now) }
            } else FitGauge(Modifier.weight(1.4f).fillMaxHeight()) { HeroGauge(s, u, it) }
            FitGauge(Modifier.weight(0.85f).fillMaxHeight(), POWER_BELOW) { LoadOrSocGauge(s, it) }
        }
        // Average speed check above the tiles on the left (speed things together), efficiency on the right.
        Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1.25f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LocalDriveExtra.current?.invoke()
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) { BatteryTiles(s, u) { Modifier.weight(1f).fillMaxHeight() } }
            }
            EfficiencyBig(s, u, onResetTrip, onResetLongTerm, Modifier.weight(1f).fillMaxHeight())
        }
    }
}

@Composable
private fun PedalBars(s: VehicleState, u: UnitPrefs) {
    PedalBar("GAS", s.pedalPct?.value?.div(100), s.pedalPct?.value?.let { "${it.toInt()}%" }, C.obd, s.pedalPct, Source.OBD)
    val b = brakePct(s, u)
    PedalBar("BRAKE", b?.div(u.brakePressureMax), b?.let { "${it.toInt()} ${u.brakePressureUnit}" }, C.red, s.brakePressureBar, Source.MFR)
}

/** Main battery temperature (EV), 12 V battery and outside temperature. */
@Composable
private fun BatteryTiles(s: VehicleState, u: UnitPrefs, inline: Boolean = false, tile: () -> Modifier) {
    if (s.isEv) MiniTile("Batt. temp", s.batteryTempC?.value?.let { u.fmtTemp(it) } ?: "N/A", s.batteryTempC, Source.MFR, tile(), fallbackTag = "7E4", inline = inline)
    MiniTile("12 V", s.batteryV?.value?.let { UnitPrefs.fmt(it, 1) + " V" } ?: "N/A", s.batteryV, Source.OBD, tile(), valueColor = twelveVoltColor(s.batteryV?.value), fallbackTag = "ATRV", inline = inline)
    MiniTile("Outside", u.fmtTemp(s.ambientC?.value), s.ambientC, Source.OBD, tile(), fallbackTag = "46", inline = inline)
}

@Composable
private fun DriveTabletPortrait(s: VehicleState, u: UnitPrefs, now: Long, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) { TurnArrow(true, s.turnLeft?.value); SrcText(s.turnLeft) }
            BeltStatus(s.beltDriver?.value, false, s.beltDriver)
            Spacer(Modifier.weight(1f))
            BeltStatus(s.beltPassenger?.value, true, s.beltPassenger)
            Column(horizontalAlignment = Alignment.CenterHorizontally) { TurnArrow(false, s.turnRight?.value); SrcText(s.turnRight) }
        }
        if (s.isEv) Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FitGauge(Modifier.weight(1f).fillMaxHeight(), POWER_BELOW) { EvSpeedGauge(s, u, it) }
            FitGauge(Modifier.weight(1f).fillMaxHeight(), POWER_BELOW) { PowerGauge(s, it, now) }
        } else FitGauge(Modifier.fillMaxWidth().weight(1f)) { HeroGauge(s, u, it) }
        LocalDriveExtra.current?.invoke()
        EfficiencyBig(s, u, onResetTrip, onResetLongTerm, Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().height(150.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            FitGauge(Modifier.weight(1f).fillMaxHeight()) { LoadOrSocGauge(s, it) }
            Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { BatteryTiles(s, u, inline = true) { Modifier.fillMaxWidth() } }
        }
    }
}

/** Efficiency with larger numbers than the phone card; stretches to the height it is given. */
@Composable
private fun EfficiencyBig(s: VehicleState, u: UnitPrefs, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit, modifier: Modifier, stacked: Boolean = false) {
    val e = s.efficiency
    val electric = e?.electric ?: s.isEv
    val (now, color) = instantText(e, u)
    val trip = u.fmtEfficiency(e?.trip, electric); val tripSub = "${u.fmtDistance(e?.tripKm ?: 0.0)} ${u.distanceUnit}"
    val long = u.fmtEfficiency(e?.lifetime, electric); val longSub = "${u.fmtOdometer(e?.lifetimeKm ?: 0.0)} ${u.distanceUnit}"
    DashCard(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            EffTitle(u.efficiencyUnit(electric))
            val src = if (e?.estimated == true) Source.EST else if (electric) Source.MFR else Source.OBD
            SourceBadge(src)
        }
        if (stacked) {
            Spacer(Modifier.weight(1f))
            EffValue("Now", now, null, if (now.any { it.isLetter() } && now != "N/A") 40 else 68, color, Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
            EfficiencyBar(e, height = 16.dp)
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                EffValue("Trip", trip, tripSub, 34, C.text, Modifier.weight(1f))
                EffValue("Long-term", long, longSub, 34, C.textDim, Modifier.weight(1f))
            }
            Spacer(Modifier.weight(1f))
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                EffValue("Now", now, null, if (now.any { it.isLetter() } && now != "N/A") 24 else 44, color, Modifier.weight(1.1f))
                EffValue("Trip", trip, tripSub, 30, C.text, Modifier.weight(0.85f))
                EffValue("Long-term", long, longSub, 30, C.textDim, Modifier.weight(1.05f))
            }
            EfficiencyBar(e, height = 12.dp)
        }
        ResetButtons(onResetTrip, onResetLongTerm, compact = true)
    }
}

@Composable
private fun EffValue(label: String, value: String, sub: String?, size: Int, color: Color, modifier: Modifier) {
    Column(modifier) {
        SectionLabel(label)
        Text(value, color = if (value == "N/A") C.textFaint else color, fontSize = size.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, maxLines = 1, softWrap = false)
        sub?.let { Text(it, color = C.textDim, fontSize = 13.sp, maxLines = 1, softWrap = false) }
    }
}

// ---------- Dynamics ----------

@Composable
private fun DynamicsTabletLandscape(s: VehicleState, u: UnitPrefs, maneuverLog: ManeuverLogState?) {
    // Column widths give twice the phone page's sizes on a 1280 × 800 dp tablet (circle 580, wheel 240, pedals 272 dp).
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        GForceBig(s, Modifier.weight(4.67f).fillMaxHeight())
        Column(Modifier.weight(2f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SteeringBig(s, Modifier.fillMaxWidth().weight(1.45f))
            BrakePedalCard(s, Modifier.fillMaxWidth().weight(1f), fill = true)
        }
        DashCard(Modifier.weight(2.27f).fillMaxHeight(), padding = 6.dp) {
            CardHeader("Pedals") {}
            PedalGauges(s, u) { Modifier.fillMaxWidth().weight(1f) }
        }
        maneuverLog?.let { ManeuverSideButtons(it, u, Modifier.width(72.dp).fillMaxHeight()) }
    }
}

@Composable
private fun DynamicsTabletPortrait(s: VehicleState, u: UnitPrefs, maneuverLog: ManeuverLogState?) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GForceBig(s, Modifier.fillMaxWidth().weight(1.9f))
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SteeringBig(s, Modifier.weight(1f).fillMaxHeight())
            DashCard(Modifier.weight(2f).fillMaxHeight()) {
                // The brake pedal switch sits in this card's header, so the gauges get the height.
                CardHeader("Pedals") {
                    val on = s.brakePedalOn?.value
                    Pill("BRAKE " + when (on) { true -> "ON"; false -> "OFF"; null -> "N/A" }, if (on == true) C.redSoft else C.textDim, if (on == true) C.redBg else C.track, fontSize = 14.sp)
                }
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) { PedalGauges(s, u) { Modifier.weight(1f).fillMaxHeight() } }
            }
        }
        maneuverLog?.let { ManeuverLogRow(it, u) }
    }
}

@Composable
private fun PedalGauges(s: VehicleState, u: UnitPrefs, area: () -> Modifier) {
    FitGauge(area()) { Gauge(s.pedalPct?.value, it, "Gas pedal", "%", s.pedalPct?.source, s.pedalPct?.tag ?: "49") }
    FitGauge(area()) {
        Gauge(brakePct(s, u), it, "Brake press.", u.brakePressureUnit, s.brakePressureBar?.source ?: Source.MFR, max = u.brakePressureMax, ticks = 8, color = C.red)
    }
}

/** The friction circle as large as the card allows; the three values sit in its empty corners. */
@Composable
private fun GForceBig(s: VehicleState, modifier: Modifier) {
    val lon = s.longitudinal(); val lat = s.lateral(); val v = s.vertical()
    DashCard(modifier, padding = 6.dp) {
        CardHeader("G-force") {
            val src = lon?.source
            Badge(if (src == Source.MFR) "CAR ESC" else if (src == Source.PHONE) "PHONE" else "ESC › PHONE", src?.let { C.source(it) } ?: C.textFaint, false)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            FitSquare(Modifier.fillMaxSize()) { FrictionCircle(lat?.value, lon?.value, it) }
            BigValue("Lat", UnitPrefs.signedG(lat?.value), Modifier.align(Alignment.TopStart), color = gColor(lat?.value), size = 26)
            Column(Modifier.align(Alignment.TopEnd), horizontalAlignment = Alignment.End) {
                BigValue("Long", UnitPrefs.signedG(lon?.value), color = gColor(lon?.value), size = 26)
            }
            BigValue("Vert", v?.value?.let { UnitPrefs.fmt(it, 2) + " g" } ?: "N/A", Modifier.align(Alignment.BottomStart), color = C.textDim, size = 26)
        }
    }
}

@Composable
private fun SteeringBig(s: VehicleState, modifier: Modifier) {
    DashCard(modifier, padding = 6.dp) {
        CardHeader("Steering") { SourceBadge(s.steeringDeg, Source.MFR) }
        FitSquare(Modifier.fillMaxWidth().weight(1f)) { SteeringWheel(s.steeringDeg?.value, it) }
        Text(
            UnitPrefs.steering(s.steeringDeg?.value), Modifier.align(Alignment.CenterHorizontally), color = if (s.steeringDeg == null) C.textFaint else C.text,
            fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = NumberFont, maxLines = 1,
        )
    }
}

// ---------- Tires ----------

@Composable
private fun TiresTabletLandscape(s: VehicleState, u: UnitPrefs, now: Long) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        TireGrid(s, u, now, compact = true, carW = 56.dp, Modifier.weight(1f).fillMaxHeight())
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TpmsNote()
            BrakeBig(s, u, Modifier.fillMaxWidth().weight(1f))
            AccelBig(s, Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
private fun TiresTabletPortrait(s: VehicleState, u: UnitPrefs, now: Long) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TireGrid(s, u, now, compact = false, carW = 72.dp, Modifier.fillMaxWidth().height(440.dp))
        TpmsNote()
        BrakeBig(s, u, Modifier.fillMaxWidth().weight(1.12f))
        AccelBig(s, Modifier.fillMaxWidth().weight(1f))
    }
}

@Composable
private fun TireGrid(s: VehicleState, u: UnitPrefs, now: Long, compact: Boolean, carW: Dp, modifier: Modifier) {
    @Composable fun ColumnScope.Tire(c: Corner) = TireCard(c, s.tires[c], u, now, compact = compact, modifier = Modifier.fillMaxWidth().weight(1f), fill = true)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) { Tire(Corner.FL); Tire(Corner.RL) }
        // The outline is 60 × 300, so its width limits the height.
        BoxWithConstraints(Modifier.width(carW).fillMaxHeight(), contentAlignment = Alignment.Center) { CarTopView(s, Modifier.fillMaxWidth(), minOf(maxHeight, maxWidth * 5f)) }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) { Tire(Corner.FR); Tire(Corner.RR) }
    }
}

@Composable
private fun BrakeBig(s: VehicleState, u: UnitPrefs, modifier: Modifier) {
    DashCard(modifier) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            FitGauge(Modifier.weight(1f).fillMaxHeight()) {
                Gauge(brakePct(s, u), it, "Brake press.", u.brakePressureUnit, s.brakePressureBar?.source ?: Source.MFR, max = u.brakePressureMax, ticks = 8, color = C.red)
            }
            Column(Modifier.weight(1.15f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceEvenly) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Brake pedal", color = C.textDim, fontSize = 16.sp)
                    val on = s.brakePedalOn?.value
                    Pill(when (on) { true -> "ON"; false -> "OFF"; null -> "N/A" }, if (on == true) C.redSoft else C.textDim, if (on == true) C.redBg else C.track, fontSize = 16.sp)
                }
                CaliperBig("Front caliper", s.caliperFrontKn?.value, u, 1f)
                CaliperBig("Rear caliper", s.caliperRearKn?.value, u, 0.75f)
                Text("Caliper force is estimated from pressure.", color = C.textFaint, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun CaliperBig(label: String, kn: Double?, u: UnitPrefs, alpha: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = C.textDim, fontSize = 15.sp, maxLines = 1)
            Text(u.fmtForce(kn), color = if (kn == null) C.textFaint else C.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        FillBar(kn?.let { u.force(it) / u.forceMax }, C.red.copy(alpha = alpha), Modifier.fillMaxWidth(), height = 14.dp)
    }
}

@Composable
private fun AccelBig(s: VehicleState, modifier: Modifier) {
    val lon = s.longitudinal()
    DashCard(modifier) {
        CardHeader("Acceleration (±1 g)") {
            Badge(
                when (lon?.source) { Source.MFR -> "CAR ESC"; Source.PHONE -> "PHONE"; else -> "CAR ESC › PHONE" },
                lon?.source?.let { C.source(it) } ?: C.textFaint, false,
            )
        }
        Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.SpaceEvenly) {
            AxisBig("Longitudinal", lon)
            AxisBig("Lateral", s.lateral())
            AxisBig("Vertical Δ1g", s.vertical()?.let { Reading(it.value - 1.0, it.source, it.tag, it.timeMs) })
            AxisBig("From speed", s.speedDerivedLongG)
        }
    }
}

@Composable
private fun AxisBig(name: String, r: Reading<Double>?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(104.dp), color = C.textDim, fontSize = 16.sp, maxLines = 1)
        AxisBar(r?.value, Modifier.weight(1f), if (r?.source == Source.EST) C.est else C.phone, height = 18.dp)
        Text(UnitPrefs.signedG(r?.value), Modifier.width(76.dp), color = if (r == null) C.textFaint else C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1)
    }
}

// ---------- Vehicle & GPS ----------

@Composable
private fun VehicleTabletLandscape(s: VehicleState, u: UnitPrefs, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1.04f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            VinBig(s, Modifier.fillMaxWidth())
            OdometerBig(s, u, Modifier.fillMaxWidth().weight(1f))
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) { StateCards(s, u) { Modifier.weight(1f).fillMaxHeight() } }
        }
        Column(Modifier.weight(1.08f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BatteriesBig(s, u, Modifier.fillMaxWidth().weight(1f), rows = true)
            GpsBig(s, u, Modifier.fillMaxWidth().weight(1f), rows = true)
        }
        EfficiencyBig(s, u, onResetTrip, onResetLongTerm, Modifier.weight(1.04f).fillMaxHeight(), stacked = true)
    }
}

@Composable
private fun VehicleTabletPortrait(s: VehicleState, u: UnitPrefs, onResetTrip: () -> Unit, onResetLongTerm: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VinBig(s, Modifier.fillMaxWidth())
        OdometerBig(s, u, Modifier.fillMaxWidth().weight(0.9f))
        Row(Modifier.fillMaxWidth().weight(0.9f), horizontalArrangement = Arrangement.spacedBy(10.dp)) { StateCards(s, u) { Modifier.weight(1f).fillMaxHeight() } }
        BatteriesBig(s, u, Modifier.fillMaxWidth().weight(1.4f))
        EfficiencyBig(s, u, onResetTrip, onResetLongTerm, Modifier.fillMaxWidth())
        GpsBig(s, u, Modifier.fillMaxWidth().weight(1.15f))
    }
}

/** Text as large as the area allows, up to [max]; [chars] is the longest text expected, so the size doesn't jump with the value. */
@Composable
private fun FitText(text: String, chars: Int, color: Color, modifier: Modifier, max: Int = 72, unit: String = "", mono: Boolean = false) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterStart) {
        // A bold digit is about 0.6 em wide (0.63 to be safe with the mono font); the unit is drawn at 0.4 of the size.
        val em = (if (mono) 0.63f else 0.6f) * maxOf(chars, text.length) + 0.26f * unit.length + (if (unit.isEmpty()) 0f else 0.15f)
        val size = minOf(maxWidth.value / em, maxHeight.value * 0.78f, max.toFloat())
        Row(horizontalArrangement = Arrangement.spacedBy((size * 0.12f).dp)) {
            Text(text, Modifier.alignByBaseline(), color = color, fontFamily = if (mono) MonoFont else NumberFont, fontSize = size.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            if (unit.isNotEmpty()) Text(unit, Modifier.alignByBaseline(), color = C.textMuted, fontSize = maxOf(size * 0.4f, 13f).sp, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun VinBig(s: VehicleState, modifier: Modifier) {
    DashCard(modifier) {
        CardHeader("VIN") { SourceBadge(s.vin, Source.OBD, "09 02") }
        FitText(s.vin?.value ?: "N/A", 17, if (s.vin == null) C.textFaint else C.text, Modifier.fillMaxWidth().height(40.dp), max = 32, mono = true)
        Text(s.vin?.value?.let { Vin.describe(it) } ?: "Read once on connect (most 2005+ cars)", color = C.textDim, fontSize = 13.sp, maxLines = 1)
        s.profileName?.let { Text("Profile: $it", color = C.textFaint, fontSize = 13.sp, maxLines = 2) }
    }
}

@Composable
private fun OdometerBig(s: VehicleState, u: UnitPrefs, modifier: Modifier) {
    DashCard(modifier) {
        CardHeader("Odometer") { SourceBadge(s.odometerKm, Source.OBD, "A6") }
        val v = s.odometerKm?.value?.let { u.distance(it) }
        val digits = v?.let { String.format(Locale.US, "%07d", kotlin.math.floor(it + 1e-6).toLong()) } ?: "-------"
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.CenterStart) {
            // 7 digits plus the unit across the card, each digit box 1.35 times as tall as it is wide.
            val w = minOf((maxWidth - 30.dp) / digits.length - 4.dp, maxHeight / 1.35f)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                digits.forEach { ch ->
                    Box(Modifier.width(w).height(w * 1.35f).clip(RoundedCornerShape(6.dp)).background(C.bg), contentAlignment = Alignment.Center) {
                        Text(ch.toString(), color = if (v == null) C.textFaint else C.text, fontFamily = MonoFont, fontSize = (w.value * 0.85f).sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(u.distanceUnit, color = C.textMuted, fontSize = 16.sp, modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

/** Outside temperature and the drive (EV) or engine state. */
@Composable
private fun StateCards(s: VehicleState, u: UnitPrefs, area: () -> Modifier) {
    DashCard(area()) {
        CardHeader("Outside") { SourceBadge(s.ambientC?.source ?: Source.OBD) }
        FitText(u.fmtTemp(s.ambientC?.value), 6, if (s.ambientC == null) C.textFaint else C.text, Modifier.fillMaxWidth().weight(1f), max = 54)
    }
    DashCard(area()) {
        CardHeader(if (s.isEv) "State" else "Engine") { SourceBadge(s.engine?.source ?: if (s.isEv) Source.MFR else Source.OBD) }
        val st = s.engine?.value
        val txt = when (st) { EngineState.ON -> if (s.isEv) "READY" else "ON"; EngineState.OFF -> "OFF"; else -> "N/A" }
        val color = when (st) { EngineState.ON -> C.greenText; EngineState.OFF -> C.textDim; else -> C.textFaint }
        FitText(txt, 6, color, Modifier.fillMaxWidth().weight(1f), max = 54)
        if (!s.isEv) Text("Run time " + (s.runTimeS?.value?.let { UnitPrefs.duration(it) } ?: "N/A"), color = C.textDim, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun BatteriesBig(s: VehicleState, u: UnitPrefs, modifier: Modifier, rows: Boolean = false) {
    DashCard(modifier) {
        CardHeader(if (s.isEv) "Batteries" else "Battery") { if (s.isEv) SourceBadge(s.hvVoltageV, Source.MFR, "7E4") else SourceBadge(s.batteryV, Source.OBD, "ATRV") }
        Stats(rows, Modifier.fillMaxWidth().weight(1f)) { cell ->
            if (s.isEv) {
                StatBig("Main", s.hvVoltageV?.value?.let { UnitPrefs.fmt(it, 0) }, "V", 4, rows, cell())
                StatBig("Main temp", s.batteryTempC?.value?.let { UnitPrefs.fmt(u.temperature(it), 0) }, u.tempUnit, 4, rows, cell())
            }
            StatBig("12 V", s.batteryV?.value?.let { UnitPrefs.fmt(it, 1) }, "V", 4, rows, cell(), twelveVoltColor(s.batteryV?.value))
        }
        if (s.isEv) {
            val lo = s.batteryTempMinC?.value; val hi = s.batteryTempMaxC?.value
            Text(
                listOfNotNull(
                    if (lo != null && hi != null) "Cell temps ${UnitPrefs.fmt(u.temperature(lo), 0)}–${u.fmtTemp(hi)}" else null,
                    s.hvCurrentA?.value?.let { "Current ${UnitPrefs.fmt(it, 0)} A" },
                ).joinToString(" · ").ifEmpty { "Main battery data comes from the battery module (7E4)" },
                color = C.textDim, fontSize = 14.sp, maxLines = 1,
            )
        }
    }
}

@Composable
private fun GpsBig(s: VehicleState, u: UnitPrefs, modifier: Modifier, rows: Boolean = false) {
    val g = s.gps?.value
    DashCard(modifier) {
        CardHeader("GPS") {
            val detail = listOfNotNull("PHONE GNSS", g?.satellites?.let { "$it sats" }, g?.accuracyM?.let { "±${it.toInt()} m" }).joinToString(" · ")
            Badge(if (g == null) "PHONE · no fix" else detail, if (g == null) C.textFaint else C.phone, false)
        }
        Stats(rows, Modifier.fillMaxWidth().weight(1f)) { cell ->
            StatBig("Speed", g?.speedKmh?.let { u.fmtSpeed(it, 1) }, u.speedUnit, 5, rows, cell())
            StatBig("Accel.", s.gpsAccelMs2?.value?.let { (if (it >= 0) "+" else "") + UnitPrefs.fmt(it / 9.80665, 2) }, "g", 5, rows, cell())
            StatBig("Heading", g?.headingDeg?.let { "${it.toInt()}°" }, g?.headingDeg?.let { UnitPrefs.compass(it) } ?: "", 4, rows, cell())
        }
    }
}

/** Three values side by side, or as rows one under the other where the card is tall and narrow. */
@Composable
private fun Stats(rows: Boolean, modifier: Modifier, content: @Composable (cell: () -> Modifier) -> Unit) {
    if (rows) Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) { content { Modifier.fillMaxWidth().weight(1f) } }
    else Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) { content { Modifier.weight(1f).fillMaxHeight() } }
}

@Composable
private fun StatBig(label: String, value: String?, unit: String, chars: Int, row: Boolean, modifier: Modifier, color: Color = C.text) {
    val box = modifier.clip(RoundedCornerShape(12.dp)).background(C.cardInner).padding(horizontal = 10.dp, vertical = if (row) 2.dp else 8.dp)
    val c = if (value == null) C.textFaint else color
    if (row) Row(box, verticalAlignment = Alignment.CenterVertically) {
        SectionLabel(label, Modifier.weight(0.75f))
        FitText(value ?: "N/A", chars, c, Modifier.weight(1f).fillMaxHeight(), max = 54, unit = unit)
    } else Column(box) {
        SectionLabel(label)
        FitText(value ?: "N/A", chars, c, Modifier.fillMaxWidth().weight(1f), max = 54, unit = unit)
    }
}
