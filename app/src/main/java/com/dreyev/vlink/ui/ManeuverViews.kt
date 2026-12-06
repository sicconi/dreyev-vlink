package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.data.ManeuverLogger
import com.dreyev.vlink.obd.ManeuverEvent
import com.dreyev.vlink.obd.ManeuverTuning
import com.dreyev.vlink.obd.ManeuverType
import com.dreyev.vlink.obd.UnitPrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Chip color per event: green = smooth, then yellow → amber → orange → red with severity. */
fun maneuverColor(t: ManeuverType): Color = when (t) {
    ManeuverType.LANE_CHANGE_SMOOTH -> C.green
    ManeuverType.LANE_CHANGE_UNSIGNALED -> Color(0xFFF4D03F)
    ManeuverType.QUICK_LANE_CHANGE -> C.lowAmber
    ManeuverType.ABORTED_LANE_CHANGE -> Color(0xFFFF8C42)
    ManeuverType.DRIFT_CORRECTED -> C.red
}

fun maneuverShortName(t: ManeuverType): String = when (t) {
    ManeuverType.LANE_CHANGE_SMOOTH -> "Smooth lane change"
    ManeuverType.LANE_CHANGE_UNSIGNALED -> "No signal"
    ManeuverType.QUICK_LANE_CHANGE -> "Quick lane change"
    ManeuverType.ABORTED_LANE_CHANGE -> "Aborted change"
    ManeuverType.DRIFT_CORRECTED -> "Drift corrected"
}

/** Small pill shown for a few seconds after an event: arrow for the side, short name, color. */
@Composable
fun ManeuverChip(e: ManeuverEvent, modifier: Modifier = Modifier, onReject: (() -> Unit)? = null) {
    // Large enough to read at a glance from the driver's seat; on the phone a tap on
    // "Not right" rejects the detection without opening the review.
    val color = maneuverColor(e.type)
    val arrow = if (e.type == ManeuverType.ABORTED_LANE_CHANGE) "⇄" else if (e.side > 0) "←" else "→"
    Row(
        modifier.clip(RoundedCornerShape(30.dp)).background(C.card).border(3.dp, color, RoundedCornerShape(30.dp))
            .padding(start = 22.dp, end = if (onReject != null) 6.dp else 22.dp, top = if (onReject != null) 6.dp else 10.dp, bottom = if (onReject != null) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(arrow, color = color, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(maneuverShortName(e.type), color = color, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (onReject != null) androidx.compose.foundation.layout.Box(
            Modifier.size(52.dp).clip(androidx.compose.foundation.shape.CircleShape).background(C.red)
                .border(2.dp, C.redSoft, androidx.compose.foundation.shape.CircleShape)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Not right", onClick = onReject),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(com.dreyev.vlink.R.drawable.ic_thumb_down), contentDescription = "Not right",
                modifier = Modifier.size(28.dp), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White),
            )
        }
    }
}

/**
 * Trip review: every event counts as right unless the driver taps "Not right". Objections are
 * left out of the score and make that kind of event stricter from then on.
 */
@Composable
fun ManeuverReviewDialog(
    items: List<ManeuverLogger.Reviewed>,
    u: UnitPrefs,
    onObject: (Long) -> Unit,
    onUndo: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val kept = items.filter { !it.objected }.map { it.event }
    val score = ManeuverTuning.smoothness(kept)
    val time = SimpleDateFormat("h:mm:ss a", Locale.US)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = C.card,
        confirmButton = { TextButton(onDismiss) { Text("Done", color = C.obd, fontWeight = FontWeight.SemiBold) } },
        title = {
            Column {
                Text("Trip review", color = C.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (items.isEmpty()) "No lane changes or corrections detected yet."
                    else "Smoothness $score / 100 · ${kept.count { it.type == ManeuverType.LANE_CHANGE_SMOOTH }} smooth · ${kept.count { it.needsReview }} to review",
                    color = C.textDim, fontSize = 13.sp,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Everything here counts as correct. Tap \"Not right\" on anything the app got wrong; it gets stricter for that kind of event.", color = C.textFaint, fontSize = 12.sp)
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items.reversed(), key = { it.id }) { r ->
                        val e = r.event
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    maneuverShortName(e.type) + " · " + e.sideName,
                                    color = if (r.objected) C.textFaint else maneuverColor(e.type), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    time.format(Date(e.startMs)) + " · " + UnitPrefs.fmt(u.speed(e.speedKmh), 0) + " " + u.speedUnit + " · " + "%.1f s".format(e.durationS) +
                                        (if (r.objected) " · marked not right" else ""),
                                    color = C.textFaint, fontSize = 12.sp,
                                )
                            }
                            if (r.objected) TextButton({ onUndo(r.id) }) { Text("Undo", color = C.textDim) }
                            else TextButton({ onObject(r.id) }) { Text("Not right", color = C.red, fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        },
    )
}

/** This drive's events (except ones marked "Not right") as map pins. */
fun maneuverPins(items: List<com.dreyev.vlink.data.ManeuverLogger.Reviewed>, u: UnitPrefs): List<MapPin> {
    val fmt = java.text.SimpleDateFormat("h:mm:ss a", java.util.Locale.US)
    return items.filter { !it.objected && it.lat != null && it.lon != null }.map { r ->
        val e = r.event
        MapPin(
            r.id, r.lat!!, r.lon!!, maneuverColor(e.type), maneuverShortName(e.type) + " · " + e.sideName,
            fmt.format(java.util.Date(e.startMs)) + " · " + UnitPrefs.fmt(u.speed(e.speedKmh), 0) + " " + u.speedUnit,
        )
    }
}
