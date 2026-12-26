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
 * Live vehicle detection: frames from the rear camera (through [CameraHub], so event clips keep
 * recording) go to an on-phone MediaPipe detector (EfficientDet-Lite0, COCO classes, no network),
 * then to [VehicleTracker] for distance and time to collision.
 * Runs while anyone needs it: the Camera page ([USER_PAGE]) and/or an active trip ([USER_TRIP],
 * for near-miss detection, in the background too). Without the page it runs at most
 * [BACKGROUND_FPS] frames a second to save battery and heat.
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
        /** Vehicles moving into our lane, by track id. */
        val cutIns: Map<Int, com.dreyev.vlink.obd.CutInEstimator.CutIn> = emptyMap(),
        val timeMs: Long = System.currentTimeMillis(),
    ) {
        /** Whether the object's box (its bottom center) is in our lane; null when the lane isn't known. */
        fun inLane(v: TrackedVehicle): Boolean? = lanes?.inLane((v.box.left + v.box.right) / 2, v.box.bottom)

        /** In our path: in our lane when the lane lines are known, else in the middle third of the frame. */
        fun inPath(v: TrackedVehicle): Boolean =
            inLane(v) ?: (kotlin.math.abs((v.box.left + v.box.right) / 2 - image.width / 2f) < image.width / 6f)

        /** The object straight ahead: the nearest one in our path (signs aside). */
        fun ahead(): TrackedVehicle? =
            vehicles.filter { it.hits >= 2 && it.distanceM != null && it.group != com.dreyev.vlink.obd.ObjectGroup.SIGN && inPath(it) }
                .minByOrNull { it.distanceM!! }

        /** What the near-miss detector needs from this frame. */
        fun roadView(): com.dreyev.vlink.obd.RoadView {
            val a = ahead()
            val both = lanes?.left != null && lanes.right != null
            return com.dreyev.vlink.obd.RoadView(timeMs, if (both) lanes?.offsetM?.toDouble() else null, a?.box?.label, a?.distanceM?.toDouble(), a?.ttcS?.toDouble())
        }
    }

    private val _frame = MutableStateFlow<Frame?>(null)
    val frame: StateFlow<Frame?> = _frame
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val exec = Executors.newSingleThreadExecutor()
    private var detector: ObjectDetector? = null          // exec thread only
    private val tracker = VehicleTracker()                // exec thread only
    private val laneFinder = com.dreyev.vlink.obd.LaneFinder()   // exec thread only: fallback without the model
    private val cutIn = com.dreyev.vlink.obd.CutInEstimator()     // exec thread only
    /**
     * The lane model is much heavier than the vehicle detector, so it runs on its own thread
     * ([laneExec]) a few times a second, and the detector uses its latest result without waiting.
     */
    private val laneExec = Executors.newSingleThreadExecutor()
    private val laneModel = LaneModel(context)                    // laneExec thread only (GPU delegate is bound to it)
    @Volatile private var laneModelFailed = !Edition.laneModel
    @Volatile private var laneError: String? = null
    @Volatile private var lastLane: LaneModel.Result? = null
    @Volatile private var laneBusy = false
    /** Bumped when lanes are reset (rotation, stop), so a result from before is dropped. */
    @Volatile private var laneGen = 0
    private var laneStartT = 0L                                   // exec thread only
    @Volatile private var laneRate = 0f
    private var laneDoneT = 0L                                    // laneExec thread only
    private var laneGpuGood = 0                                   // laneExec thread only
    /** Lanes run ~3 a second on a steady straight, as fast as they can in bends or when unsteady. */
    private val lanePacer = com.dreyev.vlink.obd.LanePacer()     // written on laneExec, read anywhere
    private var lum = IntArray(0)
    /** Focal length / sensor long side; ~65° horizontal view until the camera tells us. */
    @Volatile private var focalRatio = (0.5 / tan(Math.toRadians(32.5))).toFloat()
    @Volatile private var focalMm = 0f
    @Volatile private var activeW = 0f
    @Volatile private var activeH = 0f
    private var opticsLogged = false
    private var analysis: ImageAnalysis? = null
    /** Who needs the camera now. Main thread. */
    private val users = LinkedHashSet<String>()
    /** Sees each upright frame on the analysis thread (the bitmap is reused afterwards: copy it). */
    @Volatile var frameTap: ((Bitmap) -> Unit)? = null
    @Volatile private var pageOpen = false
    private val _running = MutableStateFlow(false)
    /** True while the detector is running (for the page, a trip, or both). */
    val running: StateFlow<Boolean> = _running
    private var lastT = 0L
    private var fps = 0f
    private var gapMs = 0f
    @Volatile private var accurate = false
    private var loadedAccurate = false                    // exec thread only
    private var load: Load? = null
    private var loadAt = 0L
    private var lastCpuMs = -1L
    private var lastCpuWall = 0L

    @Volatile private var gpu = false
    private var loadedGpu = false                         // exec thread only: what was asked when loaded
    private var gpuFailed = false                         // exec thread only
    /**
     * The detector on the GPU (LiteRT), when the GPU setting is on. It is tried after the CPU has
     * run [CPU_SAMPLES] frames, timed for [TRIAL_FRAMES], and kept only if clearly faster than the
     * CPU; otherwise the CPU stays for this camera run. Exec thread only.
     */
    private var gpuDet: RoadDetector? = null
    private var gpuTrial = 0
    private var gpuVerdict: String? = null                // why the CPU is used despite the setting
    private val cpuMs = ArrayList<Long>()
    private val gpuMs = ArrayList<Long>()

    @Volatile private var lanesOn = true
    /** Lane lines on or off (off saves the lane model's work). */
    fun setLanes(v: Boolean) { lanesOn = v }

    /**
     * A GPU driver can take the whole app down (a native crash Java can't catch). So before the
     * GPU is first used a marker file is written, and it is removed after [GPU_OK_FRAMES] good
     * frames. If the app starts and finds it, the GPU crashed last time: it stays off until the
     * person picks it again, and the page says why.
     */
    private val gpuMarker = java.io.File(context.filesDir, "vision-gpu-trial")
    private val _gpuCrashed = MutableStateFlow<String?>(null)
    /** Set when the GPU crashed the app last time: what was starting on it ("detector" or "lanes"). */
    val gpuCrashed: StateFlow<String?> = _gpuCrashed

    init {
        if (gpuMarker.exists()) {
            val what = try { gpuMarker.readText().trim() } catch (_: Exception) { "" }.ifEmpty { "detector" }
            gpuMarker.delete()
            _gpuCrashed.value = what
            AppLog.event("vision: the GPU crashed the app last time (while starting the $what): GPU kept off")
        }
    }

    private fun markGpu(stage: String?) {
        try { if (stage == null) gpuMarker.delete() else gpuMarker.writeText(stage) } catch (_: Exception) {}
    }

    /** Run the models on the GPU (falls back to the CPU if the phone can't). Takes effect on the next frame. */
    fun setGpu(v: Boolean) {
        if (v && _gpuCrashed.value != null) return   // until the person picks GPU again: [retryGpu]
        gpu = v
    }

    /** The person picked GPU again after a crash: try it once more. */
    fun retryGpu() { _gpuCrashed.value = null; gpu = true }

    /** Fast (Lite0, 320 px) or accurate (Lite2, 448 px, ~2-3x slower). Takes effect on the next frame. */
    fun setAccurate(v: Boolean) { accurate = v }

    /** The phone turned: frames keep coming out upright. Main thread. */
    fun setRotation(rotation: Int) {
        val ia = analysis ?: return
        if (ia.targetRotation != rotation) { ia.targetRotation = rotation; resetLanes(); exec.execute { laneFinder.reset(); tracker.clear(); cutIn.clear() } }
    }

    /**
     * Main thread. [user] is who needs the frames ([USER_PAGE] or [USER_TRIP]); the camera keeps
     * running until every user has called [stop]. [rotation] is the display rotation, so frames
     * come out upright.
     */
    fun start(user: String, rotation: Int) {
        main.removeCallbacks(shutdown)
        users += user
        pageOpen = USER_PAGE in users
        if (analysis != null) { if (user == USER_PAGE) setRotation(rotation); return }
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
        ia.setAnalyzer(exec) { img -> try { analyze(img) } catch (e: Throwable) { onError(e) } finally { img.close() } }
        analysis = ia
        hub.attach(KEY, ia) { cam -> if (cam == null) _error.value = "Camera could not start" else readOptics(cam) }
        _running.value = true
        AppLog.event("vision: started for $users")
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val shutdown = Runnable { if (users.isEmpty()) shutDown() }

    /**
     * Main thread. When the page closes, the camera and models are kept for [PAGE_GRACE_MS]: the
     * page is rebuilt on every rotation and tab switch, and reloading the models each time cost
     * more than keeping them (Dec 13 log: ~10 restarts in 3 min).
     */
    fun stop(user: String) {
        if (!users.remove(user)) return
        pageOpen = USER_PAGE in users
        if (users.isNotEmpty()) { AppLog.event("vision: $user done, still running for $users"); return }
        main.removeCallbacks(shutdown)
        if (user == USER_PAGE) main.postDelayed(shutdown, PAGE_GRACE_MS) else shutDown()
    }

    private fun shutDown() {
        val ia = analysis ?: return
        analysis = null
        ia.clearAnalyzer()
        hub.detach(KEY)
        resetLanes(close = true)
        exec.execute { tracker.clear(); cutIn.clear(); laneFinder.reset(); closeDetectors(); gpuVerdict = null; lastT = 0; fps = 0f; gapMs = 0f; lastCpuMs = -1 }
        _frame.value = null
        _running.value = false
        AppLog.event("vision: stopped")
    }

    private fun resetLanes(close: Boolean = false) {
        laneGen++; lastLane = null
        laneExec.execute { if (close) laneModel.close() else laneModel.reset(); lanePacer.reset(); laneRate = 0f; laneDoneT = 0 }
    }

    /** Starts the lane model on [bmp] on its own thread. Detector thread. */
    private fun startLanes(bmp: Bitmap, gpuNow: Boolean, t: Long) {
        laneBusy = true; laneStartT = t
        val gen = laneGen
        laneExec.execute {
            try {
                if (gpuNow && laneGpuGood < GPU_OK_FRAMES) markGpu("lanes")
                if (!gpuNow) laneGpuGood = 0
                val lt = SystemClock.uptimeMillis()
                val res = laneModel.run(bmp, gpuNow)
                Perf.add(Perf.K.LANES, SystemClock.uptimeMillis() - lt)
                if (gpuNow && laneGpuGood < GPU_OK_FRAMES && ++laneGpuGood == GPU_OK_FRAMES) { markGpu(null); AppLog.event("lanes: GPU running fine") }
                val now = SystemClock.uptimeMillis()
                if (laneDoneT > 0) { val inst = 1000f / (now - laneDoneT).coerceAtLeast(1); laneRate = if (laneRate == 0f) inst else laneRate + (inst - laneRate) * 0.2f }
                laneDoneT = now
                val before = lanePacer.reason
                lanePacer.update(res.lanes, now)
                if (lanePacer.reason != before) AppLog.event("lanes: " + (lanePacer.reason?.let { "faster ($it, bend %.2f, moved %.2f)".format(lanePacer.bend, lanePacer.jitter) } ?: "back to ~3/s"))
                if (gen == laneGen && lanesOn) lastLane = res
            } catch (e: Throwable) {
                AppLog.error("lanes: model failed, using the simple lane finder", e)
                laneError = (e.message ?: e.javaClass.simpleName).take(80); laneModelFailed = true
            } finally { laneBusy = false }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readOptics(cam: Camera) {
        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sz = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val pix = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val act = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (f != null && sz != null && f > 0f) {
                // The physical size is the whole pixel array; pictures come from the active area only.
                val kx = if (pix != null && act != null && pix.width > 0) act.width().toFloat() / pix.width else 1f
                val ky = if (pix != null && act != null && pix.height > 0) act.height().toFloat() / pix.height else 1f
                focalMm = f; activeW = sz.width * kx; activeH = sz.height * ky
                AppLog.event("vision: lens %.2f mm, active sensor area %.2fx%.2f mm (pixel array %s, active %s)".format(f, activeW, activeH, pix, act))
            }
        } catch (e: Exception) { AppLog.error("vision: optics", e) }
    }

    private var errors = 0
    private fun onError(e: Throwable) {
        if (errors++ < 3) AppLog.error("vision: frame", e)
        _error.value = e.message ?: e.javaClass.simpleName
    }

    private var lastAnalyzedT = 0L
    /** Upright frames, reused: the screen and the lane model each hold one for a moment. */
    private val pool = FramePool(4)
    private fun analyze(img: ImageProxy) {
        // Only a trip needs the frames (page closed): fewer frames, less battery and heat.
        val t0 = SystemClock.uptimeMillis()
        // Page open: at most PAGE_FPS (the GPU could do 30/s, which heated the phone to 95% of its
        // limit on Dec 14); trip only: BACKGROUND_FPS.
        // (8 ms slack: a frame arriving a little early shouldn't be skipped for a whole extra frame.)
        if (t0 - lastAnalyzedT < 1000 / (if (pageOpen) PAGE_FPS else BACKGROUND_FPS) - 8) return
        lastAnalyzedT = t0
        if ((detector != null || gpuDet != null) && loadedAccurate != accurate) { closeDetectors(); gpuVerdict = null; tracker.clear(); lastT = 0 }
        val gpuNow = gpu
        if (!gpuNow && gpuDet != null) { closeGpuDet(); AppLog.event("vision: detector back on the CPU (GPU setting off)") }
        if (!gpuNow) gpuVerdict = null
        // Focal length in pixels: the frame's long side spans the part of the sensor it was cut
        // from (a 4:3 frame from a wider sensor drops the sides). Doesn't depend on rotation.
        val long = max(img.width, img.height).toFloat(); val short = kotlin.math.min(img.width, img.height).toFloat()
        val usedMm = if (focalMm > 0f) kotlin.math.min(max(activeW, activeH), kotlin.math.min(activeW, activeH) * long / short) else 0f
        val focalPx = if (usedMm > 0f) focalMm / usedMm * long else focalRatio * long
        if (!opticsLogged && focalMm > 0f) { opticsLogged = true; AppLog.event("vision: %.0f° wide in the %dx%d frames (focal %.0f px)".format(Math.toDegrees(2 * kotlin.math.atan(long / 2.0 / focalPx)), img.width, img.height, focalPx)) }
        val tPrep = SystemClock.uptimeMillis()
        val bmp = pool.upright(img)
        frameTap?.let { tap -> try { tap(bmp) } catch (e: Exception) { AppLog.error("vision: frame tap", e) } }
        val t = SystemClock.uptimeMillis()
        Perf.add(Perf.K.ROAD_PREP, t - tPrep)
        val raw = detectBoxes(img, bmp, t, gpuNow)
        val inferMs = (SystemClock.uptimeMillis() - t).toInt()
        Perf.add(Perf.K.ROAD_MODEL, inferMs.toLong())
        Perf.roadOn = if (gpuDet != null) (if (gpuTrial < TRIAL_FRAMES) "GPU trial" else "GPU") else "CPU"
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val boxes = raw.mapNotNull { r ->
            val b = VisionBox(r.left.coerceAtLeast(0f), r.top.coerceAtLeast(0f), r.right.coerceAtMost(w), r.bottom.coerceAtMost(h), r.label, r.score)
            // Our own hood or dash seen as a "car": very wide and sitting on the bottom edge.
            if (b.bottom >= h - 2f && b.width > w * 0.7f) null else b
        }
        val vehicles = tracker.update(boxes, t, focalPx, h)
        // The lane model runs on its own thread, paced by [lanePacer]; vehicles don't wait
        // for it, they use its latest lanes (lanes move slowly).
        if (!lanesOn) lastLane = null
        else if (!laneModelFailed && !laneBusy && t - laneStartT >= lanePacer.intervalMs) startLanes(bmp, gpuNow, t)
        val laneRes = if (lanesOn) lastLane else null
        val lanes = when {
            !lanesOn -> null
            laneRes != null -> laneRes.lanes
            laneModelFailed -> findLanes(bmp)
            else -> null                                             // the model's first result is on its way
        }
        val cutIns = cutIn.update(vehicles, lanes, t)
        // Rate = 1 / average gap between frames (averaging 1/gap instead read high: Roberto saw
        // more than the 15/s cap on the page while the real rate was 15).
        if (lastT > 0) { val gap = (t0 - lastT).coerceAtLeast(1).toFloat(); gapMs = if (gapMs == 0f) gap else gapMs + (gap - gapMs) * 0.1f; fps = 1000f / gapMs }
        lastT = t0
        if (t - loadAt >= 2_000) { load = sampleLoad(t); loadAt = t }
        _frame.value = Frame(bmp, vehicles, fps, inferMs, img.width, img.height, if (loadedAccurate) 448 else 320, loadedAccurate, load,
            when { gpuDet != null -> gpuDet!!.processor; gpuNow && gpuVerdict != null -> "CPU ($gpuVerdict)"; else -> "CPU" }, lanes,
            laneRes?.overlay, laneRes?.rect, when {
                !lanesOn -> "lanes off"
                laneRes != null -> "lanes ${laneModel.processor} ${laneRes.ms} ms" + (if (laneRate > 0f) ", %.0f/s".format(laneRate) else "") + (lanePacer.reason?.let { " ($it)" } ?: "") +
                    (laneModel.gpuError?.takeIf { gpu }?.let { " · GPU: $it" } ?: "")
                !laneModelFailed -> "lanes: starting"
                else -> "lanes: simple finder" + (laneError?.let { " (model error: $it)" } ?: "")
            }, cutIns)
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

    private fun closeGpuDet() { gpuDet?.close(); gpuDet = null; gpuTrial = 0; gpuMs.clear(); Perf.roadOn = null }
    private fun closeDetectors() { detector?.close(); detector = null; closeGpuDet(); cpuMs.clear() }

    /** Boxes from the GPU detector when it's in use, else MediaPipe on the CPU. Exec thread. */
    private fun detectBoxes(img: ImageProxy, bmp: Bitmap, t: Long, gpuNow: Boolean): List<VisionBox> {
        // Time to try the GPU: the CPU has a baseline and nothing has ruled the GPU out yet.
        if (gpuNow && gpuDet == null && gpuVerdict == null && cpuMs.size >= CPU_SAMPLES && _gpuCrashed.value == null) {
            markGpu("detector")
            try {
                gpuDet = RoadDetector(context, loadedAccurate, VehicleTracker.KINDS.keys)
                gpuTrial = 0; gpuMs.clear()
                AppLog.event("vision: trying the detector on the ${gpuDet!!.processor} (CPU takes ${median(cpuMs)} ms)")
            } catch (e: Throwable) {
                markGpu(null)
                gpuVerdict = "no GPU"
                AppLog.error("vision: detector can't run on the GPU, staying on the CPU", e)
            }
        }
        val g = gpuDet
        if (g != null) {
            val t0 = SystemClock.uptimeMillis()
            val out = try { g.detect(bmp, MIN_SCORE, 20) } catch (e: Throwable) {
                AppLog.error("vision: GPU detector failed, back to the CPU", e)
                closeGpuDet(); markGpu(null); gpuVerdict = "GPU error"
                null
            }
            if (out != null) {
                val ms = SystemClock.uptimeMillis() - t0
                if (gpuTrial < TRIAL_FRAMES) {
                    if (++gpuTrial > WARMUP_FRAMES) gpuMs += ms
                    if (gpuTrial == TRIAL_FRAMES) {
                        val gm = median(gpuMs); val cm = median(cpuMs)
                        markGpu(null)
                        if (gm <= cm * GPU_FASTER) {
                            AppLog.event("vision: detector stays on the ${g.processor}: $gm ms vs CPU $cm ms")
                            detector?.close(); detector = null
                        } else {
                            AppLog.event("vision: GPU is not faster ($gm ms vs CPU $cm ms): detector back on the CPU")
                            closeGpuDet(); gpuVerdict = "GPU slower"
                        }
                    }
                }
                return out
            }
        }
        val det = detector ?: createDetector(img)
        val t0 = SystemClock.uptimeMillis()
        val result = det.detectForVideo(BitmapImageBuilder(bmp).build(), t)
        if (gpuNow && gpuDet == null && gpuVerdict == null) { cpuMs += SystemClock.uptimeMillis() - t0; if (cpuMs.size > 60) cpuMs.removeAt(0) }
        return result.detections().mapNotNull { d ->
            val c = d.categories().firstOrNull() ?: return@mapNotNull null
            val r = d.boundingBox()
            VisionBox(r.left, r.top, r.right, r.bottom, c.categoryName(), c.score())
        }
    }

    private fun median(l: List<Long>): Long = if (l.isEmpty()) 0 else l.sorted()[l.size / 2]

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
        // MediaPipe's GPU path crashed the app on Samsung S24+, S25+ and A55 (Dec 2026), so the
        // detector always runs on the CPU; the GPU switch moves the lane model only.
        val wantGpu = false
        val d = if (wantGpu) {
            try { make(true).also { loadedGpu = true; gpuFailed = false } }
            catch (e: Throwable) { AppLog.error("vision: GPU not available, using the CPU", e); loadedGpu = true; gpuFailed = true; make(false) }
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

    companion object {
        const val USER_PAGE = "page"
        const val USER_TRIP = "trip"
        const val PAGE_GRACE_MS = 8_000L
        /** Frame rate cap while only a trip uses the camera (TTC needs ~10/s). */
        const val BACKGROUND_FPS = 12
        /** Frame rate cap with the Camera page open (what the CPU reached before the GPU). */
        const val PAGE_FPS = 15
        private const val KEY = "vision"
        private const val MODEL = "efficientdet_lite0.tflite"
        private const val MODEL_ACCURATE = "efficientdet_lite2.tflite"
        private const val GPU_OK_FRAMES = 30
        private const val MODEL_GPU = "efficientdet_lite0_fp16.tflite"
        private const val MODEL_ACCURATE_GPU = "efficientdet_lite2_fp16.tflite"
        private const val MIN_SCORE = 0.35f
        /** CPU frames timed before the GPU is tried, GPU frames timed (the first few warm up). */
        private const val CPU_SAMPLES = 20
        private const val TRIAL_FRAMES = 25
        private const val WARMUP_FRAMES = 5
        /** The GPU is kept when it takes at most this share of the CPU's time. */
        private const val GPU_FASTER = 0.85
    }
}
