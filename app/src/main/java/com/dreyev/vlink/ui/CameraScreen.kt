package com.dreyev.vlink.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.LiveDetector
import com.dreyev.vlink.obd.TrackedVehicle
import kotlin.math.abs
import kotlin.math.min

private val TtcRed = Color(0xFFFF4D4D)
private val TtcAmber = Color(0xFFFFB020)
private val TtcGreen = Color(0xFF3DDC84)

/** Box color: red under 2 s to collision, amber under 4 s, green otherwise. */
fun ttcColor(ttc: Float?): Color = when {
    ttc == null -> TtcGreen
    ttc < 2f -> TtcRed
    ttc < 4f -> TtcAmber
    else -> TtcGreen
}

/** The vehicle straight ahead: the nearest one whose box center is in the middle third. */
fun vehicleAhead(f: LiveDetector.Frame): TrackedVehicle? {
    val w = f.image.width.toFloat()
    return f.vehicles.filter { it.hits >= 2 && it.distanceM != null && abs((it.box.left + it.box.right) / 2 - w / 2) < w / 6 }
        .minByOrNull { it.distanceM!! }
}

/** Camera page: asks for the camera, runs the detector while the page is on screen. */
@Composable
fun CameraPage(app: VLinkApp, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    val frame by app.vision.frame.collectAsState()
    val error by app.vision.error.collectAsState()
    if (granted) {
        val owner = LocalLifecycleOwner.current
        val view = LocalView.current
        DisposableEffect(owner) {
            @Suppress("DEPRECATION")
            val rotation = view.display?.rotation ?: (ctx.getSystemService(WindowManager::class.java).defaultDisplay.rotation)
            val obs = LifecycleEventObserver { _, e ->
                if (e == Lifecycle.Event.ON_START) app.vision.start(rotation)
                if (e == Lifecycle.Event.ON_STOP) app.vision.stop()
            }
            owner.lifecycle.addObserver(obs)
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) app.vision.start(rotation)
            onDispose { owner.lifecycle.removeObserver(obs); app.vision.stop() }
        }
        CameraView(frame, error, modifier)
    } else {
        Column(modifier.fillMaxSize().background(C.bg).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("The Camera page finds vehicles ahead with the rear camera, on the phone (nothing is uploaded).", color = C.text, fontSize = 18.sp, textAlign = TextAlign.Center)
            ActionButton("Allow camera", C.obd, filled = true) { ask.launch(Manifest.permission.CAMERA) }
        }
    }
}

/** The camera frame with a box, type, distance and time to collision on each vehicle. */
@Composable
fun CameraView(frame: LiveDetector.Frame?, error: String?, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (frame == null) {
            Text(error ?: "Starting camera…", color = Color.White, fontSize = 18.sp, modifier = Modifier.align(Alignment.Center))
        } else {
            Canvas(Modifier.fillMaxSize()) {
                val img = frame.image
                val k = min(size.width / img.width, size.height / img.height)
                val dw = img.width * k; val dh = img.height * k
                val ox = (size.width - dw) / 2; val oy = (size.height - dh) / 2
                drawImage(img.asImageBitmap(), dstOffset = IntOffset(ox.toInt(), oy.toInt()), dstSize = IntSize(dw.toInt(), dh.toInt()))
                val label = TextStyle(color = Color.Black, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                // Farthest first, so the nearest vehicle's label is drawn on top.
                for (v in frame.vehicles.sortedByDescending { it.distanceM ?: 0f }) {
                    if (v.hits < 2) continue
                    val b = v.box
                    val col = ttcColor(v.ttcS)
                    val tl = Offset(ox + b.left * k, oy + b.top * k)
                    drawRect(col, tl, Size(b.width * k, b.height * k), style = Stroke(3.dp.toPx()))
                    val text = buildString {
                        append(b.label)
                        v.distanceM?.let { append(" · %.0f m".format(it)) }
                        v.ttcS?.let { append(" · TTC %.1f s".format(it)) }
                    }
                    val m = tm.measure(text, label)
                    val ty = (tl.y - m.size.height - 2.dp.toPx()).coerceAtLeast(oy)
                    drawRect(col, Offset(tl.x, ty), Size(m.size.width + 8.dp.toPx(), m.size.height.toFloat()))
                    drawText(m, topLeft = Offset(tl.x + 4.dp.toPx(), ty))
                }
            }
            vehicleAhead(frame)?.let { v ->
                val col = ttcColor(v.ttcS)
                Column(Modifier.align(Alignment.TopStart).padding(12.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000)).padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Text("Ahead", color = Color(0xFFB8C2CC), fontSize = 14.sp)
                    Text("%.0f m".format(v.distanceM), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text(v.ttcS?.let { "TTC %.1f s".format(it) } ?: "not closing", color = col, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "%.0f fps · %d ms · distances approximate, passenger view only".format(frame.fps, frame.inferMs),
                color = Color(0xFFDDE3E9), fontSize = 13.sp,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
