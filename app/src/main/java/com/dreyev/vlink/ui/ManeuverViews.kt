package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
    ManeuverType.HARD_BRAKE -> Color(0xFFFF8C42)
    ManeuverType.HARSH_CORNERING, ManeuverType.TAILGATING -> C.lowAmber
    ManeuverType.STEERING_REVERSAL -> Color(0xFFFF8C42)
    ManeuverType.UNSAFE_LANE_CHANGE, ManeuverType.CLOSE_CALL, ManeuverType.EVASIVE_SWERVE -> C.red
    ManeuverType.NEAR_MISS, ManeuverType.NEAR_MISS_SWERVE -> Color(0xFFFF2D55)
    ManeuverType.DISTRACTED -> C.red
    ManeuverType.DROWSY -> Color(0xFFB04DFF)
    ManeuverType.SIGHTING -> C.obd
}

fun maneuverShortName(t: ManeuverType): String = when (t) {
    ManeuverType.LANE_CHANGE_SMOOTH -> "Smooth lane change"
    ManeuverType.LANE_CHANGE_UNSIGNALED -> "No signal"
    ManeuverType.QUICK_LANE_CHANGE -> "Quick lane change"
    ManeuverType.ABORTED_LANE_CHANGE -> "Aborted change"
    ManeuverType.DRIFT_CORRECTED -> "Drift corrected"
    ManeuverType.HARD_BRAKE -> "Hard braking"
    ManeuverType.HARSH_CORNERING -> "Harsh cornering"
    ManeuverType.STEERING_REVERSAL -> "Steering reversal"
    ManeuverType.TAILGATING -> "Too close"
    ManeuverType.UNSAFE_LANE_CHANGE -> "Tight lane change"
    ManeuverType.CLOSE_CALL -> "Close call"
    ManeuverType.EVASIVE_SWERVE -> "Evasive swerve"
    ManeuverType.NEAR_MISS -> "Near miss"
    ManeuverType.NEAR_MISS_SWERVE -> "Near miss + swerve"
    ManeuverType.DISTRACTED -> "Eyes off road"
    ManeuverType.DROWSY -> "Drowsy"
    ManeuverType.SIGHTING -> "Seen"
}

/**
 * The event's name with the driver's part in it, when the cabin camera saw one in the seconds
 * before: "Near miss · drowsy", "Hard braking · distracted".
 */
fun maneuverTitle(e: ManeuverEvent): String =
    if (e.type == ManeuverType.SIGHTING) "Seen: " + (e.note ?: "requested sight")
    else maneuverShortName(e.type) + (e.driverFactor?.let { " · $it" } ?: "")

/** Braking, cornering, close calls and following distance: no lane-change shape. */
private val ManeuverType.braking get() = this == ManeuverType.HARD_BRAKE || this == ManeuverType.CLOSE_CALL ||
    this == ManeuverType.NEAR_MISS || this == ManeuverType.NEAR_MISS_SWERVE || this == ManeuverType.EVASIVE_SWERVE ||
    this == ManeuverType.HARSH_CORNERING || this == ManeuverType.STEERING_REVERSAL || this == ManeuverType.TAILGATING ||
    this == ManeuverType.DISTRACTED || this == ManeuverType.DROWSY

/** Small pill shown for a few seconds after an event: arrow for the side, short name, color. */
@Composable
fun ManeuverChip(e: ManeuverEvent, modifier: Modifier = Modifier, onReject: (() -> Unit)? = null) {
    // Large enough to read at a glance from the driver's seat; on the phone a tap on
    // "Not right" rejects the detection without opening the review.
    val color = maneuverColor(e.type)
    val arrow = when {
        e.type == ManeuverType.ABORTED_LANE_CHANGE -> "⇄"
        e.side == 0 || (e.type.braking && !e.swerved && e.type != ManeuverType.HARSH_CORNERING) -> "!"
        e.side > 0 -> "←"
        else -> "→"
    }
    Row(
        modifier.clip(RoundedCornerShape(30.dp)).background(C.card).border(3.dp, color, RoundedCornerShape(30.dp))
            .padding(start = 22.dp, end = if (onReject != null) 6.dp else 22.dp, top = if (onReject != null) 6.dp else 10.dp, bottom = if (onReject != null) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(arrow, color = color, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(maneuverTitle(e), color = color, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (onReject != null) ThumbDownButton(onClick = onReject)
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
    tuning: ManeuverTuning? = null,
    clips: Map<Long, android.net.Uri> = emptyMap(),
    onDismiss: () -> Unit,
) {
    // Tapping a row opens that event's details card.
    var detail by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Long?>(null) }
    items.firstOrNull { it.id == detail }?.let { r -> ManeuverDetailsDialog(r, u, tuning, onObject, onUndo, clips[r.id]) { detail = null }; return }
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
                    if (items.isEmpty()) "No lane changes, hard braking or close calls detected yet."
                    else "Smoothness $score / 100 · ${kept.count { it.type == ManeuverType.LANE_CHANGE_SMOOTH }} smooth · ${kept.count { it.needsReview }} to review",
                    color = C.textDim, fontSize = 13.sp,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Everything here counts as correct. Tap the thumbs-down on anything the app got wrong; it gets stricter for that kind of event.", color = C.textFaint, fontSize = 12.sp)
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items.reversed(), key = { it.id }) { r ->
                        val e = r.event
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f).clickable { detail = r.id }) {
                                Text(
                                    maneuverTitle(e) + " · " + e.sideName,
                                    color = if (r.objected) C.textFaint else maneuverColor(e.type), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    time.format(Date(e.startMs)) + " · " + UnitPrefs.fmt(u.speed(e.speedKmh), 0) + " " + u.speedUnit + " · " + "%.1f s".format(e.durationS) +
                                        (if (r.objected) " · marked not right" else ""),
                                    color = C.textFaint, fontSize = 12.sp,
                                )
                                Text(
                                    if (e.type.braking) listOfNotNull(
                                        e.peakDecelG?.let { "braking %.2f g".format(Locale.US, it) },
                                        e.minTtcS?.let { "TTC %.1f s".format(Locale.US, it) },
                                        e.minHeadwayS?.takeIf { e.type == ManeuverType.TAILGATING }?.let { "gap %.1f s".format(Locale.US, it) },
                                        e.peakLatG.takeIf { it > 0 && (e.type == ManeuverType.HARSH_CORNERING || e.type == ManeuverType.STEERING_REVERSAL) }?.let { "%.2f g".format(Locale.US, it) },
                                        if (e.swerved) "swerved" else null,
                                    ).joinToString(" · ")
                                    else "%.2f g · %.1f° · ".format(Locale.US, e.peakLatG, kotlin.math.abs(e.peakHeadingDeg)) +
                                        (if (e.signaled) "signal on" else "no signal") + (if (e.fitT != 0.0) " · strength %.1f".format(Locale.US, kotlin.math.abs(e.fitT)) else "") +
                                        (e.minHeadwayS?.takeIf { e.type == ManeuverType.UNSAFE_LANE_CHANGE }?.let { " · gap %.1f s".format(Locale.US, it) } ?: ""),
                                    color = C.textFaint, fontSize = 12.sp,
                                )
                            }
                            if (r.objected) TextButton({ onUndo(r.id) }) { Text("Undo", color = C.textDim) }
                            else ThumbDownButton(44.dp) { onObject(r.id) }
                        }
                    }
                }
            }
        },
    )
}

/**
 * This drive's events as map pins. On the phone ([withRejected]) rejected ones stay as faded pins,
 * so a rejection can be taken back from the map; the car map leaves them out.
 */
fun maneuverPins(items: List<com.dreyev.vlink.data.ManeuverLogger.Reviewed>, u: UnitPrefs, withRejected: Boolean = false): List<MapPin> {
    val fmt = SimpleDateFormat("h:mm:ss a", Locale.US)
    return items.filter { (withRejected || !it.objected) && it.lat != null && it.lon != null }.map { r ->
        val e = r.event
        MapPin(
            r.id, r.lat!!, r.lon!!, maneuverColor(e.type), maneuverTitle(e) + " · " + e.sideName,
            fmt.format(Date(e.startMs)) + " · " + UnitPrefs.fmt(u.speed(e.speedKmh), 0) + " " + u.speedUnit,
            faded = r.objected,
        )
    }
}

/** The measurements behind a detection, as label / value pairs for the details card. */
fun maneuverFacts(e: ManeuverEvent, u: UnitPrefs, t: ManeuverTuning?): List<Pair<String, String>> {
    val fmt = SimpleDateFormat("h:mm:ss a", Locale.US)
    val metres = { m: Double -> if (!u.imperial) "%.1f m".format(Locale.US, m) else "%.1f ft".format(Locale.US, m * 3.28084) }
    val needed = t?.let {
        when (e.type) {
            ManeuverType.LANE_CHANGE_SMOOTH -> it.laneT
            ManeuverType.LANE_CHANGE_UNSIGNALED -> it.unsignaledT
            ManeuverType.QUICK_LANE_CHANGE -> if (e.signaled) it.laneT else it.quickT
            ManeuverType.ABORTED_LANE_CHANGE -> it.abortT
            else -> null
        }
    }
    return buildList {
        add("Started" to fmt.format(Date(e.startMs)))
        add("Duration" to "%.1f s".format(Locale.US, e.durationS))
        add("Speed" to UnitPrefs.fmt(u.speed(e.speedKmh), 0) + " " + u.speedUnit)
        if (e.type == ManeuverType.SIGHTING) { add("You asked for" to (e.note ?: "")); return@buildList }
        val secs = { s: Double -> "%.1f s".format(Locale.US, s) }
        e.driverLook?.let { look ->
            val extra = when {
                (e.driverGlanceS ?: 0.0) >= 0.5 -> " · " + secs(e.driverGlanceS!!)
                (e.driverEyesClosedS ?: 0.0) >= 0.5 -> " · " + secs(e.driverEyesClosedS!!)
                else -> ""
            }
            add("Driver just before" to look + extra)
        }
        e.peakDecelG?.let { add("Hardest braking" to "%.2f g".format(Locale.US, it)) }
        e.minTtcS?.let { add("Shortest time to collision" to secs(it) + (e.leadLabel?.let { l -> " ($l)" } ?: "")) }
        e.minHeadwayS?.let { add("Closest gap ahead" to secs(it) + (e.minDistanceM?.let { m -> " · " + metres(m) } ?: "")) }
        if (e.type.braking) {
            if (e.type == ManeuverType.HARSH_CORNERING || e.type == ManeuverType.STEERING_REVERSAL) add("Peak lateral" to "%.2f g".format(Locale.US, e.peakLatG))
            if (e.type == ManeuverType.TAILGATING) add("Too close for" to secs(e.durationS))
            if (e.swerved && e.type != ManeuverType.STEERING_REVERSAL) add("Swerved" to e.sideName + (e.swerveM?.let { " · " + metres(it) } ?: ""))
            e.laneCrossed?.let { if (it) add("Lane line" to "crossed") }
            if (e.minTtcS == null && e.peakDecelG != null) add("Road camera" to "no vehicle closing ahead")
            return@buildList
        }
        add("Turn signal" to when { e.signaled -> "on, " + e.sideName; e.wrongSignal -> "wrong side"; else -> "off" })
        e.laneCrossed?.let { add("Lane line (camera)" to if (it) "crossed" else "not crossed") }
        e.lateralMps?.let { add("Sideways speed" to "%.1f m/s".format(Locale.US, it)) }
        if (e.peakLatG != 0.0) add("Peak lateral" to "%.2f g".format(Locale.US, e.peakLatG))
        if (e.peakHeadingDeg != 0.0) add("Peak heading change" to "%.1f°".format(Locale.US, kotlin.math.abs(e.peakHeadingDeg)))
        when (e.type) {
            ManeuverType.DRIFT_CORRECTED -> {
                add("Drift before correction" to metres(e.creepM) + t?.let { " (needs ≥ " + metres(it.driftCreepM) + ")" }.orEmpty())
                e.busyAfterRatio?.let { add("Steering after" to "%.1f× your usual".format(Locale.US, it)) }
            }
            ManeuverType.ABORTED_LANE_CHANGE -> add("Out and back" to metres(kotlin.math.abs(e.peakOffsetM)))
            else -> add("Sideways move" to metres(kotlin.math.abs(e.netOffsetM)))
        }
        if (e.fitT != 0.0) add("Detection strength" to "%.1f".format(Locale.US, kotlin.math.abs(e.fitT)) + (needed?.let { " (needs ≥ %.1f)".format(Locale.US, it) } ?: ""))
        if (e.steerReversals > 0) add("Steering reversals" to e.steerReversals.toString())
    }
}

/** One event: what was detected, the numbers behind it, and thumbs-down / undo. */
@Composable
fun ManeuverDetailsDialog(
    r: ManeuverLogger.Reviewed, u: UnitPrefs, tuning: ManeuverTuning?,
    onObject: (Long) -> Unit, onUndo: (Long) -> Unit,
    /** The rear-camera clip of this event, when one was saved. */
    clip: android.net.Uri? = null,
    onDismiss: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxWidth().fillMaxHeight().clickable(
                interactionSource = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null, onClick = onDismiss,
            ),
            contentAlignment = Alignment.Center,
        ) { ManeuverDetailsCard(r, u, tuning, onObject, onUndo, clip, onDismiss) }
    }
}

/**
 * The details card itself. Landscape is short: the buttons (Play clip, thumbs-down, Close) sit
 * in their own column at the right, so long numbers or large system fonts can never push them
 * off the card or cover them; the numbers scroll if they don't fit. In portrait the buttons stay
 * pinned under the numbers, which scroll.
 */
@Composable
fun ManeuverDetailsCard(
    r: ManeuverLogger.Reviewed, u: UnitPrefs, tuning: ManeuverTuning?,
    onObject: (Long) -> Unit, onUndo: (Long) -> Unit, clip: android.net.Uri?, onDismiss: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val e = r.event
    val color = maneuverColor(e.type)
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val wide = cfg.screenWidthDp > cfg.screenHeightDp
    val facts = maneuverFacts(e, u, tuning)
    @Composable
    fun FactRow(k: String, v: String) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(k, color = C.textDim, fontSize = 15.sp, maxLines = 1, modifier = Modifier.weight(1f))
        Text(v, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
    val photo = androidx.compose.runtime.remember(e.photo) {
        e.photo?.let { runCatching { android.graphics.BitmapFactory.decodeFile(it)?.asImageBitmap() }.getOrNull() }
    }
    @Composable
    fun Title() = Column {
        Text(maneuverTitle(e) + " · " + e.sideName, color = if (r.objected) C.textFaint else color, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (r.objected) Text("You marked this not right", color = C.redSoft, fontSize = 14.sp)
        // Sightings: the picture of the match, with its box.
        photo?.let { androidx.compose.foundation.Image(it, null, Modifier.padding(top = 8.dp).fillMaxWidth().height(170.dp).clip(RoundedCornerShape(12.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Fit) }
    }
    @Composable
    fun PlayButton() {
        if (clip != null) Text(
            "▶  Play clip",
            Modifier.clip(RoundedCornerShape(24.dp)).background(C.obd)
                .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                    val i = android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(clip, "video/mp4")
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { ctx.startActivity(i) }
                }.padding(horizontal = 18.dp, vertical = 13.dp),
            color = C.bg, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        )
    }
    @Composable
    fun Judge() {
        if (r.objected) TextButton({ onUndo(r.id) }) { Text("Undo", color = C.textDim, fontSize = 16.sp) }
        else ThumbDownButton { onObject(r.id); onDismiss() }
    }
    @Composable
    fun CloseButton() = TextButton(onDismiss) { Text("Close", color = C.obd, fontWeight = FontWeight.SemiBold, fontSize = 16.sp) }

    val card = Modifier.padding(16.dp).widthIn(max = if (wide) 800.dp else 420.dp).clip(RoundedCornerShape(28.dp)).background(C.card)
        .clickable(interactionSource = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
    if (wide) {
        Row(card.padding(horizontal = 24.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Title()
                val half = (facts.size + 1) / 2
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    for (col in listOf(facts.take(half), facts.drop(half))) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        for ((k, v) in col) FactRow(k, v)
                    }
                }
            }
            // Buttons: their own column, always fully visible.
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                PlayButton(); Judge(); CloseButton()
            }
        }
    } else {
        Column(card.padding(horizontal = 24.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Title()
            Column(Modifier.weight(1f, fill = false).verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((k, v) in facts) FactRow(k, v)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                PlayButton(); Judge(); CloseButton()
            }
        }
    }
}

/** Round red thumbs-down: "the app got this wrong". */
@Composable
fun ThumbDownButton(size: androidx.compose.ui.unit.Dp = 52.dp, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Box(
        Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape).background(C.red)
            .border(2.dp, C.redSoft, androidx.compose.foundation.shape.CircleShape)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Not right", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            androidx.compose.ui.res.painterResource(com.dreyev.vlink.R.drawable.ic_thumb_down), contentDescription = "Not right",
            modifier = Modifier.size(size * 0.54f), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White),
        )
    }
}
