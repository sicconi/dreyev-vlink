package com.dreyev.vlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dreyev.vlink.VLinkApp

/** The trip ended with requested tasks still running: keep them, or close them. */
@Composable
fun TripEndQuestion(app: VLinkApp) {
    val q by app.trip.question.collectAsState()
    q?.let {
        // A tap beside the card isn't an answer.
        Dialog({}, DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
            TripEndCard(it.items, app.trip::keepGoing) { app.trip.close() }
        }
    }
}

@Composable
fun TripEndCard(items: List<String>, onKeep: () -> Unit, onClose: () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(shape).background(C.card).border(1.dp, C.border, shape).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Trip ended", color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text("These are paused. Keep them going?", color = C.textDim, fontSize = 16.sp)
        items.forEach { Text("•  $it", color = C.text, fontSize = 17.sp) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Choice("Keep going", false, Modifier.weight(1f), onKeep)
            Choice("Close them", true, Modifier.weight(1f), onClose)
        }
        Text("They close in 2 minutes without an answer.", color = C.textFaint, fontSize = 13.sp)
    }
}

@Composable
private fun Choice(text: String, main: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.heightIn(min = 52.dp).clip(shape).background(if (main) C.obd else Color.Transparent).border(1.dp, if (main) C.obd else C.border, shape)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (main) C.bg else C.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }
}
