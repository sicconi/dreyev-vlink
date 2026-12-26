package com.dreyev.vlink.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.SceneWatcher
import com.dreyev.vlink.obd.WatchTask

/**
 * Watch tasks on screen (phone and car): a small "Watching ..." pill while any runs, and the match
 * with its photo for a few seconds when one is found. Tap the match to close it.
 */
@Composable
fun WatchBanner(app: VLinkApp, modifier: Modifier = Modifier) {
    val tasks by app.sceneWatcher.tasks.collectAsState()
    val shown by app.sceneWatcher.shown.collectAsState()
    val paused by app.sceneWatcher.paused.collectAsState()
    WatchBannerContent(tasks, shown, modifier, paused) { app.sceneWatcher.dismiss() }
}

@Composable
fun WatchBannerContent(tasks: List<WatchTask>, shown: SceneWatcher.Shown?, modifier: Modifier = Modifier, paused: Boolean = false, onDismiss: () -> Unit = {}) {
    val s = shown
    if (s != null) {
        Column(
            modifier.widthIn(max = 360.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xF0101418)).clickable(onClick = onDismiss).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            s.photo?.let { p ->
                val img = remember(p) { p.asImageBitmap() }
                Image(img, null, Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Fit)
            }
            Text("Seen: " + s.hit.task.what, color = C.obd, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = listOf(s.hit.where, s.hit.note).filter { it.isNotBlank() }.joinToString(" · ")
            if (detail.isNotEmpty()) Text(detail, color = C.textDim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else if (tasks.isNotEmpty()) {
        Row(
            modifier.widthIn(max = 420.dp).clip(RoundedCornerShape(999.dp)).background(Color(0xE0101418)).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("◉", color = if (paused) C.textDim else C.obd, fontSize = 12.sp)
            Text((if (paused) "Watch paused: " else "Watching: ") + tasks.joinToString(" · ") { it.what }, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
