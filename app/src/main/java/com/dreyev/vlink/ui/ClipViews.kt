package com.dreyev.vlink.ui

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.dreyev.vlink.data.ManeuverLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Plays an event clip inside the app (no other app needed: the car screen can't open one).
 * An overlay, not a dialog, so it works on the car screen too.
 */
@Composable
fun ClipPlayer(uri: Uri, title: String, onClose: () -> Unit) {
    var playing by remember { mutableStateOf(true) }
    var view by remember { mutableStateOf<VideoView?>(null) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx -> VideoView(ctx).apply { setVideoURI(uri); setOnPreparedListener { it.isLooping = false; start() }; setOnCompletionListener { playing = false }; view = this } },
            modifier = Modifier.fillMaxSize().clickable {
                val v = view ?: return@clickable
                if (v.isPlaying) { v.pause(); playing = false } else { v.start(); playing = true }
            },
            onRelease = { it.stopPlayback() },
        )
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).background(Color(0x88000000), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
            Spacer(Modifier.width(10.dp))
            Pill(if (playing) "❚❚" else "▶", C.obd) { val v = view ?: return@Pill; if (v.isPlaying) { v.pause(); playing = false } else { v.start(); playing = true } }
            Spacer(Modifier.width(8.dp))
            Pill("Close", C.red, onClick = onClose)
        }
    }
}

/**
 * Car screen, parked: this drive's events with their clips (the phone has the full review).
 * An overlay over the dashboard, closed with the Close button or when the car moves.
 */
@Composable
fun CarEventsOverlay(items: List<ManeuverLogger.Reviewed>, clips: Map<Long, Uri>, onClose: () -> Unit) {
    var playing by remember { mutableStateOf<Long?>(null) }
    val time = remember { SimpleDateFormat("h:mm:ss a", Locale.US) }
    items.firstOrNull { it.id == playing }?.let { r -> clips[r.id]?.let { uri -> ClipPlayer(uri, maneuverTitle(r.event) + " · " + time.format(Date(r.event.startMs))) { playing = null }; return } }
    Column(Modifier.fillMaxSize().background(C.bg).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Events this drive", color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Pill("Close", C.red, onClick = onClose)
        }
        if (items.isEmpty()) Text("No events yet.", color = C.textDim, fontSize = 18.sp)
        // The car reports taps but no scrolling: four at a time, newest first, with Newer / Older.
        var page by remember { mutableStateOf(0) }
        val list = items.reversed()
        val pages = maxOf(1, (list.size + PER_PAGE - 1) / PER_PAGE)
        if (page >= pages) page = pages - 1
        list.drop(page * PER_PAGE).take(PER_PAGE).forEach { r ->
            val color = maneuverColor(r.event.type)
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.card).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(maneuverTitle(r.event), color = if (r.objected) C.textFaint else color, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(time.format(Date(r.event.startMs)), color = C.textDim, fontSize = 14.sp)
                }
                if (clips[r.id] != null) Pill("▶  Play clip", C.obd) { playing = r.id }
                else Text("no clip", color = C.textFaint, fontSize = 14.sp)
            }
        }
        if (pages > 1) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (page > 0) Pill("◀  Newer", C.card, C.text) { page-- }
            Text("${page + 1} / $pages", color = C.textDim, fontSize = 15.sp)
            if (page < pages - 1) Pill("Older  ▶", C.card, C.text) { page++ }
        }
    }
}

private const val PER_PAGE = 4

@Composable
internal fun Pill(label: String, color: Color, textColor: Color = C.bg, onClick: () -> Unit) {
    Text(
        label,
        Modifier.clip(RoundedCornerShape(22.dp)).background(color).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        color = textColor, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1,
    )
}
