package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.obd.SectionAverage
import com.dreyev.vlink.obd.UnitPrefs
import java.util.Locale

/** The average speed card, provided by the phone and the car screen; the Drive pages show it. */
val LocalDriveExtra = androidx.compose.runtime.staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** The card wired to the app (state, settings, Start/Stop). */
@Composable
fun AverageSpeedFor(app: com.dreyev.vlink.VLinkApp, modifier: Modifier = Modifier) {
    val avg by app.averageSpeed.status.collectAsState()
    val settings by app.settings.collectAsState()
    val limit by app.averageSpeed.limit.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AverageSpeedCard(
        avg, settings.units, limit.first, settings.avgMarginKmh,
        onStart = { app.averageSpeed.start() }, onStop = { app.averageSpeed.stop() }, onClear = { app.averageSpeed.clear() },
        onLimit = { v -> app.averageSpeed.setLimit(v); scope.launch { app.settingsRepo.setAvgLimitKmh(v) } },
        limitFromMap = limit.second,
        modifier = modifier,
    )
}

/**
 * Average speed check for section speed cameras: Start at the highway entrance, Stop at the exit.
 * Shows the running average against limit + margin, and how many seconds too fast (or to spare).
 */
@Composable
fun AverageSpeedCard(
    st: SectionAverage.Status?,
    u: UnitPrefs,
    limitKmh: Double,
    marginKmh: Double,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onLimit: (Double) -> Unit,
    modifier: Modifier = Modifier,
    /** The limit comes from OpenStreetMap (changes with the road while a section runs). */
    limitFromMap: Boolean = false,
) {
    val color = when (st?.level) {
        SectionAverage.Level.OVER -> C.red
        SectionAverage.Level.CLOSE -> Color(0xFFFFA726)
        else -> if (st?.avgKmh != null) C.green else C.text
    }
    val spd = { kmh: Double -> UnitPrefs.fmt(u.speed(kmh), 0) }
    val step = if (u.imperial) 5 * 1.609344 else 10.0
    DashCard(modifier, borderColor = if (st?.running == true && st.level == SectionAverage.Level.OVER) C.red else C.border) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (st?.running == false) "Average speed · final" else "Average speed check", color = C.textMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                if (st?.avgKmh != null) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(UnitPrefs.fmt(u.speed(st.avgKmh!!), 1), color = color, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Text(" " + u.speedUnit, color = color, fontSize = 15.sp, modifier = Modifier.padding(bottom = 5.dp))
                    }
                } else if (st?.running == true) Text("Measuring…", color = C.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                else Text("Start it at the highway entrance", color = C.textDim, fontSize = 14.sp)
            }
            // Posted limit, adjustable here; the margin is in Settings.
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (limitFromMap) "Limit · map" else "Limit", color = if (limitFromMap) C.obd else C.textMuted, fontSize = 12.sp)
                // From the map the value may be off the button grid (e.g. 45 mph): -/+ go to the next step.
                val stepped = { dir: Int ->
                    val n = limitKmh / step
                    val r = Math.round(n).toDouble()
                    (if (kotlin.math.abs(n - r) < 0.05) r + dir else if (dir > 0) Math.ceil(n) else Math.floor(n)) * step
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SmallButton("−") { onLimit(stepped(-1)) }
                    Text(spd(limitKmh), color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp))
                    SmallButton("+") { onLimit(stepped(1)) }
                }
                Text("+" + spd(marginKmh) + " " + u.speedUnit + " margin", color = C.textFaint, fontSize = 11.sp)
            }
            Box(Modifier.padding(start = 10.dp)) {
                when (st?.running) {
                    true -> BigButton("Stop", C.red, onStop)
                    else -> BigButton("Start", C.obd, onStart)
                }
            }
        }
        if (st != null) {
            val dist = if (u.imperial) st.distanceKm / 1.609344 else st.distanceKm
            val t = st.elapsedS.toLong()
            val time = if (t >= 3600) "%d:%02d:%02d".format(Locale.US, t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(Locale.US, t / 60, t % 60)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    UnitPrefs.fmt(dist, 1) + (if (u.imperial) " mi" else " km") + " · " + time + " · ticket above " + spd(st.thresholdKmh) + " " + u.speedUnit,
                    color = C.textDim, fontSize = 13.sp, modifier = Modifier.weight(1f),
                )
                if (!st.running) Text("✕", color = C.textMuted, fontSize = 18.sp, modifier = Modifier.clickable(onClick = onClear).padding(horizontal = 8.dp))
            }
            if (st.avgKmh != null) {
                val line = if (st.aheadS > 0) "%.0f s too fast".format(Locale.US, st.aheadS) +
                    (if (st.running) st.recoverKmh?.let { " · keep under ${spd(it)} ${u.speedUnit} for ${if (u.imperial) "5 mi" else "8 km"}" } ?: " · slow down" else "")
                else "%.0f s to spare".format(Locale.US, -st.aheadS)
                Text(line, color = if (st.aheadS > 0) C.red else C.textDim, fontSize = 15.sp, fontWeight = if (st.aheadS > 0) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(C.cardInner).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = C.text, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
}

@Composable
private fun BigButton(label: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(14.dp)).background(color).clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = C.bg, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
}
