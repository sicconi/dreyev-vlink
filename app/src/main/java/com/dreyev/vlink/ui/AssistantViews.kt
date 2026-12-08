package com.dreyev.vlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.data.Assistant.State
import kotlinx.coroutines.delay

/** The mic button drawn in page headers next to Settings; null where there is no assistant (car screen). */
val LocalAssistantButton = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** Round mic button: red while listening, amber while Gemini thinks. */
@Composable
fun MicButton(state: State, wake: Boolean = false, onClick: () -> Unit) {
    val (bg, fg) = when (state) {
        is State.Listening -> C.red to Color.White
        is State.Thinking -> C.lowAmber to Color.Black
        else -> C.card to C.textDim
    }
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(bg).border(1.dp, C.border, RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = "Ask the assistant" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) {
            val k = size.width / 24f
            val st = Stroke(1.8f * k, cap = StrokeCap.Round)
            drawRoundRect(fg, Offset(9f * k, 3f * k), Size(6f * k, 11f * k), CornerRadius(3f * k), style = st)
            drawArc(fg, 0f, 180f, false, Offset(5.5f * k, 6.5f * k), Size(13f * k, 11f * k), style = st)
            drawLine(fg, Offset(12f * k, 17.5f * k), Offset(12f * k, 21f * k), st.width, StrokeCap.Round)
        }
        // Green dot: listening for "Hey Drive".
        if (wake) Box(Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 7.dp).size(8.dp).clip(RoundedCornerShape(4.dp)).background(C.green))
    }
}

/** Example phrases, rotated in the panel while listening and listed in Settings. */
val VoiceExamples = listOf(
    "What's the hottest battery module?",
    "Show me the tires",
    "Switch to metric units",
    "Mark this moment",
    "How fast is the rear motor spinning?",
    "Turn on the path area",
    "Is my 12 volt battery OK?",
    "Start the trip log",
    "Use the dark theme",
    "How many lane changes this drive?",
)

/** What the assistant can do, grouped, for the "What can I ask?" list in Settings. */
val VoiceHelp = listOf(
    "Pages" to "\"Show Drive / Dynamics / Tires / Vehicle / Map / Camera\"",
    "Settings" to "Units (metric or imperial), °C or °F, theme (dark, light, system), keep screen on, satellite map, event clips. Camera page: lanes, lane lines, lane fill, path area, lanes on GPU, accurate detector.",
    "Actions" to "\"Mark this moment\", \"Start / stop the trip log\"",
    "Questions" to "Any value the app reads from the car or phone, even if no card shows it: cell and module temperatures, motor RPM and power, wheel speeds, 12 V battery, seat belts, GPS altitude and heading, efficiency, this drive's maneuvers. It can also say whether a value is normal.",
    "Hands-free" to "Say \"Hey Drive\" while the car is on and the app is open, or ask in one go: \"Hey Drive, show the tires\" (switch above).",
    "Tip" to "Ask \"What can you do?\" any time. It answers in the language you speak.",
)

/** What the assistant heard and answered, over the top of the page. Answers fade away on their own. */
@Composable
fun AssistantPanel(state: State, onDismiss: () -> Unit, onRetry: (String) -> Unit) {
    if (state is State.Idle) return
    LaunchedEffect(state) {
        when (state) {
            is State.Answer -> { delay(8_000L + state.answer.length * 60L); onDismiss() }
            is State.Error -> { delay(10_000); onDismiss() }
            else -> Unit
        }
    }
    Box(Modifier.fillMaxSize().padding(top = 64.dp, start = 12.dp, end = 12.dp), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().shadow(10.dp, RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).background(C.card)
                .border(1.dp, C.border, RoundedCornerShape(16.dp)).clickable(onClick = onDismiss).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val (label, labelColor) = when (state) {
                is State.Listening -> "Listening…" to C.red
                is State.Thinking -> "Thinking…" to C.lowAmber
                is State.Answer -> "Assistant" to C.greenText
                is State.Error -> "Assistant" to C.redSoft
                State.Idle -> "" to C.text
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = labelColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                // Which Gemini model answered and how long it took, so a slow answer has an explanation.
                if (state is State.Answer && state.via.isNotEmpty()) Text("  ·  ${state.via}", color = C.textFaint, fontSize = 13.sp, maxLines = 1)
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                Text("✕", color = C.textFaint, fontSize = 16.sp)
            }
            val question = when (state) {
                is State.Listening -> state.heard
                is State.Thinking -> state.question
                is State.Answer -> state.question
                is State.Error -> state.question
                State.Idle -> null
            }
            if (state is State.Listening && state.heard.isEmpty()) {
                // Rotate example phrases until speech starts, so the driver learns what to ask.
                var i by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf((System.currentTimeMillis() / 1000 % VoiceExamples.size).toInt()) }
                LaunchedEffect(Unit) { while (true) { delay(2_500); i = (i + 1) % VoiceExamples.size } }
                Text("Try: “${VoiceExamples[i]}”", color = C.textDim, fontSize = 17.sp)
            } else question?.let { Text("“$it”", color = C.textDim, fontSize = 15.sp) }
            when (state) {
                is State.Answer -> Text(state.answer, color = C.text, fontSize = 20.sp, lineHeight = 26.sp)
                is State.Error -> {
                    Text(state.message, color = C.text, fontSize = 17.sp)
                    state.question?.let { q ->
                        Text("Try again", color = C.greenText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onRetry(q) }.padding(vertical = 6.dp))
                    }
                }
                else -> Unit
            }
        }
    }
}
