package com.dreyev.vlink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import com.dreyev.vlink.obd.TrackedVehicle
import com.dreyev.vlink.obd.VehicleTracker
import com.dreyev.vlink.obd.VisionBox
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.tan

/**
 * Live vehicle detection for the Camera page: frames from the rear camera (through [CameraHub],
 * so event clips keep recording) go to an on-phone MediaPipe detector (EfficientDet-Lite0, COCO
 * classes, no network), then to [VehicleTracker] for distance and time to collision.
 * Runs only while the Camera page is on screen.
 */
class LiveDetector(private val context: Context, private val hub: CameraHub) {
    /** Phone load, sampled every 2 s. Android lets an app see only its own CPU use, not the GPU. */
    class Load(
        /** This app's CPU use as % of the whole phone (all cores). */
        val cpuPct: Float?,
        /** Thermal headroom: 100 % = the phone starts throttling. Null where the phone doesn't report it. */
        val headroomPct: Float?,
        val batteryC: Float?,
    )

    class Frame(
        val image: Bitmap, val vehicles: List<TrackedVehicle>, val fps: Float, val inferMs: Int,
        /** Camera frame size (before rotation) and the model's input size. */
        val camW: Int = image.width, val camH: Int = image.height, val modelPx: Int = 320,
        val accurate: Boolean = false, val load: Load? = null,
        /** Where the detector runs: "CPU", "GPU", or "CPU (no GPU)" after a failed GPU start. */
        val processor: String = "CPU",
        /** Our lane's lines in [image] pixels; null sides when not found. */
        val lanes: com.dreyev.vlink.obd.LaneResult? = null,
        /** The lane model's view (markings and road), drawn over [laneRect] of the frame. */
        val laneOverlay: Bitmap? = null,
        val laneRect: android.graphics.RectF? = null,
        /** "TwinLiteNet · GPU · 24 ms", or the fallback finder. */
        val laneInfo: String? = null,
    ) {
        /** Whether the object's box (its bottom center) is in our lane; null when the lane isn't known. */
        fun inLane(v: TrackedVehicle): Boolean? = lanes?.inLane((v.box.left + v.box.right) / 2, v.box.bottom)
    }

    private val _frame = MutableStateFlow<Frame?>(null)
    val frame: StateFlow<Frame?> = _frame
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val exec = Executors.newSingleThreadExecutor()
    private var detector: ObjectDetector? = null          // exec thread only
    private val tracker = VehicleTracker()                // exec thread only
    private val laneFinder = com.dreyev.vlink.obd.LaneFinder()   // exec thread only: fallback without the model
    private val laneModel = LaneModel(context)                    // exec thread only
    private var laneModelFailed = false
    private var lastLane: LaneModel.Result? = null
    private var lastLaneT = 0L
    private var lum = IntArray(0)
    /** Focal length / sensor long side; ~65° horizontal view until the camera tells us. */
    @Volatile private var focalRatio = (0.5 / tan(Math.toRadians(32.5))).toFloat()
    private var analysis: ImageAnalysis? = null
    private var lastT = 0L
    private var fps = 0f
    @Volatile private var accurate = false
    private var loadedAccurate = false                    // exec thread only
    private var load: Load? = null
    private var loadAt = 0L
    private var lastCpuMs = -1L
    private var lastCpuWall = 0L

    @Volatile private var gpu = false
    private var loadedGpu = false                         // exec thread only: what was asked when loaded
    private var gpuFailed = false                         // exec thread only

    /** Run the detector on the GPU (falls back to the CPU if the phone can't). Takes effect on the next frame. */
    fun setGpu(v: Boolean) { gpu = v }

    /** Fast (Lite0, 320 px) or accurate (Lite2, 448 px, ~2-3x slower). Takes effect on the next frame. */
    fun setAccurate(v: Boolean) { accurate = v }

    /** The phone turned: frames keep coming out upright. Main thread. */
    fun setRotation(rotation: Int) {
        val ia = analysis ?: return
        if (ia.targetRotation != rotation) { ia.targetRotation = rotation; exec.execute { laneFinder.reset(); laneModel.reset(); lastLane = null; tracker.clear() } }
    }

    /** Main thread. [rotation] is the display rotation, so frames come out upright. */
    fun start(rotation: Int) {
        if (analysis != null) return
        _error.value = null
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
        ia.setAnalyzer(exec) { img -> try { analyze(img) } catch (e: Exception) { onError(e) } finally { img.close() } }
        analysis = ia
        hub.attach(KEY, ia) { cam -> if (cam == null) _error.value = "Camera could not start" else readOptics(cam) }
        AppLog.event("vision: started")
    }

    fun stop() {
        val ia = analysis ?: return
        analysis = null
        ia.clearAnalyzer()
        hub.detach(KEY)
        exec.execute { tracker.clear(); laneFinder.reset(); laneModel.close(); lastLane = null; detector?.close(); detector = null; lastT = 0; fps = 0f; lastCpuMs = -1 }
        _frame.value = null
        AppLog.event("vision: stopped")
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readOptics(cam: Camera) {
        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sz = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (f != null && sz != null && f > 0f) {
                focalRatio = f / max(sz.width, sz.height)
                AppLog.event("vision: lens %.2f mm, sensor %.2fx%.2f mm (%.0f° wide)".format(f, sz.width, sz.height, Math.toDegrees(2 * kotlin.math.atan(0.5 / focalRatio))))
            }
        } catch (e: Exception) { AppLog.error("vision: optics", e) }
    }

    private var errors = 0
    private fun onError(e: Exception) {
        if (errors++ < 3) AppLog.error("vision: frame", e)
        _error.value = e.message ?: e.javaClass.simpleName
    }

    private fun analyze(img: ImageProxy) {
        if (detector != null && (loadedAccurate != accurate || loadedGpu != gpu)) { detector?.close(); detector = null; tracker.clear(); lastT = 0 }
        val det = detector ?: createDetector(img)
        // The focal length in pixels doesn't depend on the rotation: use the unrotated long side.
        val focalPx = focalRatio * max(img.width, img.height)
        val raw = img.toBitmap()
        val deg = img.imageInfo.rotationDegrees
        val bmp = if (deg == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        val t = SystemClock.uptimeMillis()
        val result = det.detectForVideo(BitmapImageBuilder(bmp).build(), t)
        val inferMs = (SystemClock.uptimeMillis() - t).toInt()
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val boxes = result.detections().mapNotNull { d ->
            val c = d.categories().firstOrNull() ?: return@mapNotNull null
            val r = d.boundingBox()
            val b = VisionBox(r.left.coerceAtLeast(0f), r.top.coerceAtLeast(0f), r.right.coerceAtMost(w), r.bottom.coerceAtMost(h), c.categoryName(), c.score())
            // Our own hood or dash seen as a "car": very wide and sitting on the bottom edge.
            if (b.bottom >= h - 2f && b.width > w * 0.7f) null else b
        }
        val vehicles = tracker.update(boxes, t, focalPx, h)
        // The lane model runs about 6 times a second; lanes move slowly, so reuse in between.
        var laneRes: LaneModel.Result? = null
        if (!laneModelFailed) {
            laneRes = lastLane?.takeIf { t - lastLaneT < LANE_EVERY_MS && it.overlay.width > 0 }
            if (laneRes == null) {
                laneRes = try { laneModel.run(bmp, gpu) } catch (e: Throwable) {
                    AppLog.error("lanes: model failed, using the simple lane finder", e); laneModelFailed = true; null
                }
                if (laneRes != null) { lastLane = laneRes; lastLaneT = t }
            }
        }
        val lanes = laneRes?.lanes ?: findLanes(bmp)
        if (lastT > 0) { val inst = 1000f / (t - lastT).coerceAtLeast(1); fps = if (fps == 0f) inst else fps + (inst - fps) * 0.1f }
        lastT = t
        if (t - loadAt >= 2_000) { load = sampleLoad(t); loadAt = t }
        _frame.value = Frame(bmp, vehicles, fps, inferMs, img.width, img.height, if (loadedAccurate) 448 else 320, loadedAccurate, load,
            when { !loadedGpu -> "CPU"; gpuFailed -> "CPU (no GPU)"; else -> "GPU" }, lanes,
            laneRes?.overlay, laneRes?.rect, laneRes?.let { "lanes ${laneModel.processor} ${it.ms} ms" } ?: "lanes: simple finder")
        if (_error.value != null) _error.value = null
    }

    /** Lane lines on a 320 px wide grayscale copy (a few ms), scaled back to the frame. */
    private fun findLanes(bmp: Bitmap): com.dreyev.vlink.obd.LaneResult {
        val sw = 320; val sh = (bmp.height * sw / bmp.width).coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        if (lum.size != sw * sh) lum = IntArray(sw * sh)
        small.getPixels(lum, 0, sw, 0, 0, sw, sh)
        if (small !== bmp) small.recycle()
        for (i in lum.indices) { val c = lum[i]; lum[i] = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8 }
        return laneFinder.update(lum, sw, sh).scaled(bmp.width / sw.toFloat())
    }

    /**
     * The GPU runs the float16 models (the int8 ones are made for the CPU). If the phone's GPU
     * can't run it, fall back to the CPU and say so on the page.
     */
    private fun createDetector(img: ImageProxy): ObjectDetector {
        loadedAccurate = accurate
        fun make(onGpu: Boolean): ObjectDetector {
            val model = when {
                onGpu && loadedAccurate -> MODEL_ACCURATE_GPU
                onGpu -> MODEL_GPU
                loadedAccurate -> MODEL_ACCURATE
                else -> MODEL
            }
            val base = BaseOptions.builder().setModelAssetPath(model)
            if (onGpu) base.setDelegate(com.google.mediapipe.tasks.core.Delegate.GPU)
            return ObjectDetector.createFromOptions(
                context,
                ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(base.build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setScoreThreshold(MIN_SCORE)
                    .setMaxResults(20)
                    .setCategoryAllowlist(VehicleTracker.KINDS.keys.toList())
                    .build(),
            ).also { AppLog.event("vision: model $model on ${if (onGpu) "GPU" else "CPU"}, frames ${img.width}x${img.height}") }
        }
        val wantGpu = gpu
        val d = if (wantGpu) {
            try { make(true).also { loadedGpu = true; gpuFailed = false } }
            catch (e: Exception) { AppLog.error("vision: GPU not available, using the CPU", e); loadedGpu = true; gpuFailed = true; make(false) }
        } else make(false).also { loadedGpu = false; gpuFailed = false }
        detector = d
        return d
    }

    private fun sampleLoad(now: Long): Load {
        val cpu = android.os.Process.getElapsedCpuTime()
        val pct = if (lastCpuMs >= 0 && now > lastCpuWall)
            100f * (cpu - lastCpuMs) / ((now - lastCpuWall) * Runtime.getRuntime().availableProcessors()) else null
        lastCpuMs = cpu; lastCpuWall = now
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val head = if (android.os.Build.VERSION.SDK_INT >= 30) pm.getThermalHeadroom(10).takeIf { !it.isNaN() }?.times(100f) else null
        val batt = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.div(10f)
        // Headroom can be NaN between samples on some phones: keep the last good value.
        return Load(pct, head ?: load?.headroomPct, batt)
    }

    private companion object {
        const val KEY = "vision"
        const val MODEL = "efficientdet_lite0.tflite"
        const val MODEL_ACCURATE = "efficientdet_lite2.tflite"
        const val LANE_EVERY_MS = 150L
        const val MODEL_GPU = "efficientdet_lite0_fp16.tflite"
        const val MODEL_ACCURATE_GPU = "efficientdet_lite2_fp16.tflite"
        const val MIN_SCORE = 0.35f
    }
}
