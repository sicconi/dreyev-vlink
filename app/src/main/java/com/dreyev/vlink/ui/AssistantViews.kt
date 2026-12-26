package com.dreyev.vlink.ui

import androidx.compose.animation.core.animateFloat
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
import com.dreyev.vlink.data.Edition
import com.dreyev.vlink.data.Assistant.State
import kotlinx.coroutines.delay

/** The mic button drawn in page headers next to Settings; null where there is no assistant (car screen). */
val LocalAssistantButton = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** Gemini-style colors (blue to violet) for "Gemini is working on it". */
private val GeminiBrush = listOf(Color(0xFF4F8DF7), Color(0xFF8E6FE8), Color(0xFFD96C9A))

/** Four-point sparkle in Gemini-style colors: the request is handled by Gemini (in the cloud). */
@Composable
fun GeminiSparkle(size: androidx.compose.ui.unit.Dp, pulse: Boolean = false) {
    val scale = if (pulse) {
        val tr = androidx.compose.animation.core.rememberInfiniteTransition(label = "sparkle")
        tr.animateFloat(0.78f, 1f, androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(650), androidx.compose.animation.core.RepeatMode.Reverse), label = "s").value
    } else 1f
    Canvas(Modifier.size(size).semantics { contentDescription = "Gemini" }) {
        val c = center; val r = this.size.minDimension / 2f * scale; val w = r * 0.22f
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(c.x, c.y - r)
            quadraticTo(c.x + w, c.y - w, c.x + r, c.y)
            quadraticTo(c.x + w, c.y + w, c.x, c.y + r)
            quadraticTo(c.x - w, c.y + w, c.x - r, c.y)
            quadraticTo(c.x - w, c.y - w, c.x, c.y - r)
            close()
        }
        drawPath(path, androidx.compose.ui.graphics.Brush.linearGradient(GeminiBrush, Offset(c.x - r, c.y + r), Offset(c.x + r, c.y - r)))
    }
}

/** Small green phone: the command was done on the phone, no Gemini. */
@Composable
fun PhoneBadge(size: androidx.compose.ui.unit.Dp) {
    Canvas(Modifier.size(size).semantics { contentDescription = "On phone" }) {
        val k = this.size.width / 24f
        drawRoundRect(C.green, Offset(6.5f * k, 2f * k), Size(11f * k, 20f * k), CornerRadius(2.5f * k))
        drawRoundRect(Color.Black.copy(alpha = 0.55f), Offset(8f * k, 4.5f * k), Size(8f * k, 13f * k), CornerRadius(1f * k))
        drawCircle(Color.Black.copy(alpha = 0.55f), 1f * k, Offset(12f * k, 19.6f * k))
    }
}

/** Round mic button: red while listening, a pulsing Gemini sparkle while Gemini works. */
@Composable
fun MicButton(state: State, wake: Boolean = false, onClick: () -> Unit) {
    val (bg, fg) = when (state) {
        is State.Listening -> C.red to Color.White
        else -> C.card to C.textDim
    }
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(bg).border(1.dp, C.border, RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = "Ask the assistant" },
        contentAlignment = Alignment.Center,
    ) {
        if (state is State.Thinking) GeminiSparkle(24.dp, pulse = true) else Canvas(Modifier.size(20.dp)) {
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
val VoiceExamples = listOfNotNull(
    "What's the hottest battery module?".takeIf { Edition.gemini },
    "Show me the tires",
    "Switch to metric units",
    "Mark this moment",
    "How fast is the rear motor spinning?".takeIf { Edition.gemini },
    "Turn on the path area",
    "Is my 12 volt battery OK?".takeIf { Edition.gemini },
    "Start the trip log",
    "Use the dark theme",
    "How many lane changes this drive?".takeIf { Edition.gemini },
)

/** What the assistant can do, grouped, for the "What can I ask?" list in Settings. */
val VoiceHelp = listOfNotNull(
    "Pages" to "\"Show Drive / Dynamics / Tires / Vehicle / Map / Camera\"",
    "Settings" to "Units (metric or imperial), °C or °F, theme (dark, light, system), keep screen on, satellite map, event clips. Camera page: lanes, lane lines, lane fill, path area, lanes on GPU, accurate detector.",
    "Actions" to "\"Mark this moment\", \"Start / stop the trip log\"",
    ("Questions" to "Any value the app reads from the car or phone, even if no card shows it: cell and module temperatures, motor RPM and power, wheel speeds, 12 V battery, seat belts, GPS altitude and heading, efficiency, this drive's maneuvers. It can also say whether a value is normal.").takeIf { Edition.gemini },
    "Hands-free" to "Say \"Hey Drive\" while the car is on and the app is open, or ask in one go: \"Hey Drive, show the tires\" (switch above). After each answer it keeps listening for 8 seconds, so you can give the next command without \"Hey Drive\"; silence closes it.",
    "Fast commands" to "Page switches, on/off settings, units, theme, trip log and \"Mark this moment\" are done right on the phone (green phone icon), in a fraction of a second." +
        if (Edition.gemini) " Questions go to Gemini (colored sparkle) and take a few seconds." else "",
    ("Tip" to "Ask \"What can you do?\" any time. It answers in the language you speak.").takeIf { Edition.gemini },
)

/** What the assistant heard and answered, over the top of the page. Answers fade away on their own. */
@Composable
fun AssistantPanel(state: State, onDismiss: () -> Unit, onRetry: (String) -> Unit) {
    // A "Hey Drive" that nobody followed with speech stays invisible (likely a false wake).
    if (state is State.Idle || (state is State.Listening && state.quiet)) return
    LaunchedEffect(state) {
        when (state) {
            is State.Answer -> { delay(9_000L + state.answer.length * 80L); onDismiss() }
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
                is State.Listening -> (if (state.followUp) "Still listening…" else "Listening…") to C.red
                is State.Thinking -> "Asking Gemini…" to Color(0xFF8E9CF5)
                is State.Answer -> (if (state.local) "Done" else "Gemini") to (if (state.local) C.greenText else Color(0xFF8E9CF5))
                is State.Error -> "Assistant" to C.redSoft
                State.Idle -> "" to C.text
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Where the request is handled: green phone = on the phone, instantly; sparkle = Gemini, takes a few seconds.
                when {
                    state is State.Thinking -> GeminiSparkle(18.dp, pulse = true)
                    state is State.Answer && state.local -> PhoneBadge(18.dp)
                    state is State.Answer -> GeminiSparkle(18.dp)
                    else -> null
                }?.let { androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp)) }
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
            if (state is State.Listening && state.previous.isNotEmpty()) Text(state.previous, color = C.textFaint, fontSize = 14.sp, maxLines = 3)
            if (state is State.Listening && state.heard.isEmpty() && state.followUp) {
                Text("Say another command, no need for “Hey Drive”. Silence closes this.", color = C.textDim, fontSize = 17.sp)
            } else if (state is State.Listening && state.heard.isEmpty()) {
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
