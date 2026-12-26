package com.dreyev.vlink.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.VoiceSampler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Records the person's "Hey Drive" takes and a minute of normal talk, for training a model on their voice. */
@Composable
fun VoiceSamplesScreen(app: VLinkApp, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val sampler = remember { VoiceSampler(ctx) }
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf("intro") }   // intro, takes, talk, done
    var take by remember { mutableIntStateOf(0) }
    var prompt by remember { mutableStateOf("") }
    var level by remember { mutableFloatStateOf(0f) }
    var saved by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    // The microphone is ours while this screen is open: "Hey Drive" pauses.
    DisposableEffect(Unit) { app.assistant.wakeHold.value = true; onDispose { job?.cancel(); app.assistant.wakeHold.value = false } }
    BackHandler { onBack() }

    fun runTakes() {
        job = scope.launch {
            phase = "takes"
            for (i in take until VoiceSampler.TAKES) {
                take = i
                prompt = "Get ready…"; level = 0f
                delay(1_200)
                prompt = "Say “Hey Drive” ${VoiceSampler.HINTS[i % VoiceSampler.HINTS.size]}"
                val p = sampler.record("hey-drive-%02d".format(i + 1), 2.5) { level = it }
                if (p == null) { error = "Couldn't use the microphone."; phase = "intro"; return@launch }
                saved++
            }
            take = VoiceSampler.TAKES
            phase = "talk"; prompt = ""
        }
    }

    fun runTalk() {
        job = scope.launch {
            phase = "talking"
            prompt = "Talk normally for a minute: read something aloud, describe the road, chat. Don't say “Hey Drive”."
            val p = sampler.record("talk", 60.0) { level = it }
            if (p == null) { error = "Couldn't use the microphone."; phase = "talk"; return@launch }
            saved++
            phase = "done"
        }
    }

    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) runTakes() else error = "The recordings need the microphone." }

    Column(Modifier.fillMaxSize().background(C.bg)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Text("‹", color = C.text, fontSize = 26.sp) }
            Text("Teach “Hey Drive” your voice", color = C.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when (phase) {
                "intro" -> {
                    Text("Do this parked, ideally in the car with the engine on and the phone in its mount. It takes about 3 minutes:", color = C.textDim, fontSize = 16.sp)
                    Text("1. 20 takes of “Hey Drive”, 2.5 seconds each. The screen tells you when and how to say it.\n2. One minute of normal talk.", color = C.text, fontSize = 16.sp)
                    Text("Files go to ${"Downloads/dreyev-vlink/" + VoiceSampler.SUB}. Upload them to the project chat when you're done.", color = C.textDim, fontSize = 14.sp)
                    BigButton(if (take > 0) "Continue from take ${take + 1}" else "Start recording") {
                        error = null
                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) runTakes()
                        else mic.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                "takes", "talking" -> {
                    if (phase == "takes") Text("Take ${take + 1} of ${VoiceSampler.TAKES}", color = C.textMuted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(prompt, color = if (prompt.startsWith("Get")) C.textDim else C.greenText, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
                    LevelBar(level)
                    BigButton("Stop") { job?.cancel(); phase = if (phase == "takes") "intro" else "talk" }
                }
                "talk" -> {
                    Text("All ${VoiceSampler.TAKES} takes saved. Last step: one minute of normal talk, so the model learns what isn't “Hey Drive”.", color = C.text, fontSize = 17.sp)
                    BigButton("Record 1 minute of talk") { runTalk() }
                    BigButton("Skip") { phase = "done" }
                }
                "done" -> {
                    Text("Done: $saved recordings saved in Downloads/dreyev-vlink/${VoiceSampler.SUB}.", color = C.greenText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text("Upload that folder's files to the project chat (or attach them in a message) and I'll train “Hey Drive” on your voice.", color = C.text, fontSize = 16.sp)
                    BigButton("Close") { onBack() }
                }
            }
            error?.let { Text(it, color = C.red, fontSize = 15.sp) }
        }
    }
}

@Composable
private fun BigButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(14.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun LevelBar(level: Float) {
    Box(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).background(C.track)) {
        Box(Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).height(14.dp).clip(RoundedCornerShape(7.dp)).background(if (level > 0.9f) C.red else C.green))
    }
}
