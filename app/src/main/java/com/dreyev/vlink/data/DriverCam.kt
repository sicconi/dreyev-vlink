package com.dreyev.vlink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import com.dreyev.vlink.obd.DriverMonitor
import com.dreyev.vlink.obd.DriverState
import com.dreyev.vlink.obd.FaceSample
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import kotlin.math.atan2

/**
 * In-cabin camera: the phone's front camera watches the driver, alongside the road camera
 * (Android concurrent cameras, through [CameraHub]). An on-phone MediaPipe Face Landmarker
 * (no network, nothing recorded) gives head angle, eye gaze and eye closure ~[FPS] times a
 * second; [DriverMonitor] turns those into attention (eyes on road, long glances, PERCLOS,
 * microsleeps). Users like [LiveDetector]: the Camera page and/or a trip.
 */
class DriverCam(private val context: Context, private val hub: CameraHub) {
    /** A small upright copy of the last frame with the eye points, for the Camera page. */
    class View(
        val bitmap: Bitmap, val eyes: List<Pair<Float, Float>>, val faceBox: android.graphics.RectF?, val ms: Int, val fps: Float,
        /** Head axes from the nose: origin, then the ends of the X (sideways), Y (up) and Z (facing) axes, 0..1 of the frame. */
        val axes: List<Pair<Float, Float>> = emptyList(),
        /** Outline points of the driver's left and right eye, and the mouth's box (0..1 of the frame). */
        val eyeLeft: List<Pair<Float, Float>> = emptyList(),
        val eyeRight: List<Pair<Float, Float>> = emptyList(),
        val mouth: android.graphics.RectF? = null,
    )

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "driver-cam").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private var analysis: ImageAnalysis? = null
    private var landmarker: FaceLandmarker? = null
    private val users = LinkedHashSet<String>()
    /** Sees each upright frame on the analysis thread (the bitmap is reused afterwards: copy it). */
    @Volatile var frameTap: ((android.graphics.Bitmap) -> Unit)? = null
    @Volatile private var lastT = 0L
    private var fps = 0f
    /** One frame buffer (the frame isn't kept after the face model has run). */
    private val pool = FramePool(1)
    /** Driver panels on screen; the thumbnail is made only while there is one. */
    val viewers = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile var speedKmh: () -> Double = { 0.0 }
    /** Recent eye aspect ratios per eye, for each eye's usual "open" shape. */
    private val openL = ArrayDeque<Double>()
    private val openR = ArrayDeque<Double>()

    /** 0 = as open as usual, 1 = shut. The usual open shape = the 80th percentile of the last ~30 s. */
    private fun closure(hist: ArrayDeque<Double>, ear: Double): Double {
        hist.addLast(ear); while (hist.size > 300) hist.removeFirst()
        if (hist.size < 20) return 0.0
        val open = hist.sorted()[hist.size * 4 / 5].coerceAtLeast(1e-3)
        return (1.0 - ear / open).coerceIn(0.0, 1.0)
    }

    /** Attention, fed on the camera thread; read [state] anywhere. */
    val monitor = DriverMonitor { AppLog.event("driver: $it") }
    private val _state = MutableStateFlow<DriverState?>(null)
    val state: StateFlow<DriverState?> = _state
    private val _view = MutableStateFlow<View?>(null)
    val view: StateFlow<View?> = _view
    private val _last = MutableStateFlow<FaceSample?>(null)
    /** The last raw face numbers (for the drive log). */
    val last: StateFlow<FaceSample?> = _last
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running
    /** Why the cabin camera can't run with the road camera on this phone, if so. */
    val note: StateFlow<String?> get() = hub.frontNote

    @Volatile private var turned = 0

    fun setRotation(rotation: Int) { turned = rotation; analysis?.let { if (it.targetRotation != rotation) it.targetRotation = rotation } }

    fun start(user: String, rotation: Int) {
        main.removeCallbacks(shutdown)
        users += user
        if (analysis != null) { setRotation(rotation); return }
        _error.value = null
        turned = rotation
        val ia = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build(),
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setTargetRotation(rotation)
            .build()
        ia.setAnalyzer(exec) { img -> try { analyze(img) } catch (e: Throwable) { onError(e) } finally { img.close() } }
        analysis = ia
        // If Android lists no rear + front pair, the hub tries the front camera on its own with this.
        hub.frontDirect = { onRunning, onFailed ->
            DirectFrontCamera(
                context, main, exec, rotation = { turned }, wants = { due(SystemClock.uptimeMillis()) },
                onFrame = { bmp ->
                    try { val t = SystemClock.uptimeMillis(); analyze(bmp, t) } catch (e: Throwable) { onError(e) }
                },
                onRunning = { _error.value = null; onRunning() }, onFailed = onFailed,
            )
        }
        hub.attach(KEY, ia, frontCamera = true) { cam -> if (cam == null && hub.frontNote.value == null) _error.value = "Cabin camera could not start" }
        _running.value = true
        AppLog.event("driver cam: started for $users")
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val shutdown = Runnable { if (users.isEmpty()) shutDown() }

    /** Main thread. After the page closes the camera and model stay for a few seconds (rotation, tab switch). */
    fun stop(user: String) {
        if (!users.remove(user) || users.isNotEmpty()) return
        main.removeCallbacks(shutdown)
        if (user == USER_PAGE) main.postDelayed(shutdown, LiveDetector.PAGE_GRACE_MS) else shutDown()
    }

    private fun shutDown() {
        val ia = analysis ?: return
        analysis = null
        ia.clearAnalyzer()
        hub.detach(KEY)
        exec.execute { landmarker?.close(); landmarker = null; synchronized(monitor) { monitor.reset() }; lastT = 0; fps = 0f; openL.clear(); openR.clear() }
        _state.value = null; _view.value = null; _last.value = null
        _running.value = false
        AppLog.event("driver cam: stopped")
    }

    private fun onError(e: Throwable) {
        AppLog.error("driver cam: frame failed", e)
        _error.value = e.message ?: e.javaClass.simpleName
    }

    private fun analyze(img: ImageProxy) {
        val t = SystemClock.uptimeMillis()
        if (due(t)) analyze(pool.upright(img), t)
    }

    private fun due(t: Long): Boolean {
        // Below 20 mph (no driver alerts there) half the rate is enough for eye closure and gaze;
        // full rate whenever the driver panel is on screen, for testing.
        val rate = if (speedKmh() < SLOW_KMH && viewers.get() <= 0) SLOW_FPS else FPS
        return t - lastT >= 1000 / rate
    }

    /** One upright frame, taken at [t] (uptime ms). Analysis thread. */
    private fun analyze(bmp: Bitmap, t: Long) {
        val now = System.currentTimeMillis()
        val lm = landmarker ?: FaceLandmarker.createFromOptions(
            context,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(2)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .build(),
        ).also { landmarker = it; AppLog.event("driver cam: face model on CPU, frames ${bmp.width}x${bmp.height}") }
        frameTap?.let { tap -> try { tap(bmp) } catch (e: Exception) { AppLog.error("driver cam: frame tap", e) } }
        val tm = SystemClock.uptimeMillis()
        Perf.add(Perf.K.FACE_PREP, tm - t)
        val result = lm.detectForVideo(BitmapImageBuilder(bmp).build(), t)
        val ms = (SystemClock.uptimeMillis() - t).toInt()
        Perf.add(Perf.K.FACE_MODEL, SystemClock.uptimeMillis() - tm)
        if (lastT > 0) { val inst = 1000f / (t - lastT).coerceAtLeast(1); fps = if (fps == 0f) inst else fps + (inst - fps) * 0.2f }
        lastT = t
        // The driver = the biggest face (nearest the phone); a passenger may be in view too.
        val faces = result.faceLandmarks()
        val idx = faces.indices.maxByOrNull { i ->
            val xs = faces[i].map { it.x() }; val ys = faces[i].map { it.y() }
            (xs.max() - xs.min()) * (ys.max() - ys.min())
        }
        val sample = if (idx == null) FaceSample(now, false, speedKmh = speedKmh()) else {
            val shapes = result.faceBlendshapes().orElse(null)?.getOrNull(idx)?.associate { it.categoryName() to it.score().toDouble() } ?: emptyMap()
            fun b(n: String) = shapes[n] ?: 0.0
            val m = result.facialTransformationMatrixes().orElse(null)?.getOrNull(idx)
            // Column-major 4x4; rotation R(row, col) = m[col * 4 + row]. Yaw + = toward the
            // driver's left, pitch + = nose up (canonical face model axes). Signs to check in the car.
            val yaw = if (m != null) Math.toDegrees(atan2(m[8].toDouble(), m[10].toDouble())) else 0.0
            val pitch = if (m != null) Math.toDegrees(atan2(m[9].toDouble(), m[10].toDouble())) else 0.0
            val roll = if (m != null) Math.toDegrees(atan2(m[1].toDouble(), m[0].toDouble())) else 0.0
            val gazeLeft = ((b("eyeLookOutLeft") - b("eyeLookInLeft")) + (b("eyeLookInRight") - b("eyeLookOutRight"))) / 2
            val gazeUp = ((b("eyeLookUpLeft") + b("eyeLookUpRight")) - (b("eyeLookDownLeft") + b("eyeLookDownRight"))) / 2
            // Per eye. "Left" = the driver's own left eye (face mesh points 362-263); with the head
            // turned, the far eye is squashed and scores badly, so the one the camera sees better
            // (wider on the image) decides alone.
            val pts = faces[idx]
            // Distances in pixels (x and y are fractions of different sizes).
            val fw = bmp.width.toDouble(); val fh = bmp.height.toDouble()
            fun width(a: Int, c: Int) = pts.getOrNull(a)?.let { p -> pts.getOrNull(c)?.let { q -> kotlin.math.hypot((p.x() - q.x()) * fw, (p.y() - q.y()) * fh) } } ?: 0.0
            val wLeft = width(362, 263); val wRight = width(33, 133)
            // Eye closure from the eyelid points (eye aspect ratio), each eye against its own
            // usual open shape: works one eye at a time, unlike the model's blink scores, which
            // tend to move together (Dec 2026: a wink didn't register).
            val earL = if (wLeft > 0) (width(385, 380) + width(387, 373)) / (2 * wLeft) else null
            val earR = if (wRight > 0) (width(160, 144) + width(158, 153)) / (2 * wRight) else null
            // The model's blink score is the second opinion: the eye farther from the phone is
            // partly hidden, and the mesh fills it in from the near eye, so its lids barely move
            // (Dec 2026: with both eyes shut only the near one turned red).
            val l = maxOf(earL?.let { closure(openL, it) } ?: 0.0, b("eyeBlinkLeft"))
            val r = maxOf(earR?.let { closure(openR, it) } ?: 0.0, b("eyeBlinkRight"))
            // Mouth opening from the inner lips (height / width), with the model's jawOpen as a second opinion.
            val mw = width(78, 308)
            val mar = if (mw > 0) width(13, 14) / mw else 0.0
            val mouth = maxOf(b("jawOpen"), ((mar - 0.1) / 0.6).coerceIn(0.0, 1.0))
            val eye = when {
                wLeft < wRight * FAR_EYE_RATIO -> r
                wRight < wLeft * FAR_EYE_RATIO -> l
                else -> (l + r) / 2
            }
            FaceSample(
                now, true, yaw, pitch, GAZE_SIGN * gazeLeft * GAZE_YAW_DEG, gazeUp * GAZE_PITCH_DEG,
                eye, speedKmh(), roll, mouth, eyeClosedLeft = l, eyeClosedRight = r,
            )
        }
        _last.value = sample
        _state.value = synchronized(monitor) { monitor.add(sample) }
        // Thumbnail with the eye outline points: only while the driver panel is on screen
        // (detection itself runs regardless).
        if (viewers.get() <= 0) { if (_view.value != null) _view.value = null; return }
        val scale = THUMB_PX.toFloat() / maxOf(bmp.width, bmp.height)
        val thumb = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        val eyes = idx?.let { i -> EYE_POINTS.mapNotNull { p -> faces[i].getOrNull(p)?.let { it.x() to it.y() } } } ?: emptyList()
        val eyesLeft = idx?.let { i -> LEFT_EYE.mapNotNull { p -> faces[i].getOrNull(p)?.let { it.x() to it.y() } } } ?: emptyList()
        val eyesRight = idx?.let { i -> RIGHT_EYE.mapNotNull { p -> faces[i].getOrNull(p)?.let { it.x() to it.y() } } } ?: emptyList()
        val mouth = idx?.let { i ->
            val mp = MOUTH.mapNotNull { p -> faces[i].getOrNull(p) }
            if (mp.isEmpty()) null else android.graphics.RectF(mp.minOf { it.x() }, mp.minOf { it.y() }, mp.maxOf { it.x() }, mp.maxOf { it.y() })
        }
        val box = idx?.let { i ->
            val xs = faces[i].map { it.x() }; val ys = faces[i].map { it.y() }
            android.graphics.RectF(xs.min(), ys.min(), xs.max(), ys.max())
        }
        // Head axes: the rotation's columns are the face's own X, Y, Z in camera space (x right,
        // y up, z toward the camera); on the image y points down.
        val axes = idx?.let { i ->
            val m = result.facialTransformationMatrixes().orElse(null)?.getOrNull(i) ?: return@let null
            val nose = faces[i].getOrNull(1) ?: return@let null
            val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
            val len = 0.22f * minOf(w, h)
            val ox = nose.x() * w; val oy = nose.y() * h
            listOf(nose.x() to nose.y()) + listOf(0, 4, 8).map { c -> (ox + len * m[c]) / w to (oy - len * m[c + 1]) / h }
        } ?: emptyList()
        _view.value = View(thumb, eyes, box, ms, fps, axes, eyesLeft, eyesRight, mouth)
        if (_error.value != null) _error.value = null
    }

    companion object {
        const val USER_PAGE = LiveDetector.USER_PAGE
        const val USER_TRIP = LiveDetector.USER_TRIP
        /** Face frames a second: plenty for blinks (100-400 ms) and glances. */
        const val FPS = 10
        private const val KEY = "driver"
        private const val MODEL = "face_landmarker.task"
        private const val THUMB_PX = 480   // the panel zooms in on the face, so keep detail
        /** Below this (20 mph) the face model runs at [SLOW_FPS]. */
        const val SLOW_KMH = 32.2
        const val SLOW_FPS = 5
        /** Blendshape eye-look (0..1) to degrees: eyes turn about +-30° sideways, +-20° up/down. */
        private const val GAZE_YAW_DEG = 30.0
        private const val GAZE_PITCH_DEG = 20.0
        /** Flip if eye gaze turns out mirrored against the head yaw in the drive logs. */
        private const val GAZE_SIGN = 1.0
        /** Eye outline points of the 478-point face mesh (both eyes) for the thumbnail. */
        private val EYE_POINTS = listOf(33, 160, 158, 133, 153, 144, 362, 385, 387, 263, 373, 380, 468, 473)
        /** Face mesh: the driver's left eye (image right on an unmirrored frame) and right eye, with iris centers. */
        private val LEFT_EYE = listOf(362, 385, 387, 263, 373, 380, 473)
        private val RIGHT_EYE = listOf(33, 160, 158, 133, 153, 144, 468)
        private val MOUTH = listOf(61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291, 409, 270, 269, 267, 0, 37, 39, 40, 185)
        /** An eye this much narrower than the other is turned away from the camera. */
        private const val FAR_EYE_RATIO = 0.7
    }
}
