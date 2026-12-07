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
    class Frame(val image: Bitmap, val vehicles: List<TrackedVehicle>, val fps: Float, val inferMs: Int)

    private val _frame = MutableStateFlow<Frame?>(null)
    val frame: StateFlow<Frame?> = _frame
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val exec = Executors.newSingleThreadExecutor()
    private var detector: ObjectDetector? = null          // exec thread only
    private val tracker = VehicleTracker()                // exec thread only
    /** Focal length / sensor long side; ~65° horizontal view until the camera tells us. */
    @Volatile private var focalRatio = (0.5 / tan(Math.toRadians(32.5))).toFloat()
    private var analysis: ImageAnalysis? = null
    private var lastT = 0L
    private var fps = 0f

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
        exec.execute { tracker.clear(); detector?.close(); detector = null; lastT = 0; fps = 0f }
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
        val det = detector ?: ObjectDetector.createFromOptions(
            context,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.VIDEO)
                .setScoreThreshold(MIN_SCORE)
                .setMaxResults(12)
                .setCategoryAllowlist(VehicleTracker.SIZES.keys.toList())
                .build(),
        ).also { detector = it }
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
        if (lastT > 0) { val inst = 1000f / (t - lastT).coerceAtLeast(1); fps = if (fps == 0f) inst else fps + (inst - fps) * 0.1f }
        lastT = t
        _frame.value = Frame(bmp, vehicles, fps, inferMs)
        if (_error.value != null) _error.value = null
    }

    private companion object {
        const val KEY = "vision"
        const val MODEL = "efficientdet_lite0.tflite"
        const val MIN_SCORE = 0.35f
    }
}
