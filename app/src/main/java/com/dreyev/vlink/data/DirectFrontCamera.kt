package com.dreyev.vlink.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * The front camera opened straight through Android, beside the rear one that CameraX runs. Only
 * for when Android doesn't list a rear + front pair ([CameraHub]): CameraX refuses to try then,
 * though the phone may well manage it. If Android says no here too, [onFailed] gets the reason
 * and the road camera carries on alone.
 *
 * [start] and [stop] on the main thread; [onFrame] gets upright frames on [frameExec] (the bitmap
 * is reused for the next frame); [onRunning] and [onFailed] come on the main thread.
 */
class DirectFrontCamera(
    context: Context,
    private val main: Handler,
    private val frameExec: Executor,
    /** Surface.ROTATION_* the phone is held at now. */
    private val rotation: () -> Int,
    /** Is a frame wanted now? Asked before the costly conversion. */
    private val wants: () -> Boolean,
    private val onFrame: (Bitmap) -> Unit,
    private val onRunning: () -> Unit,
    private val onFailed: (String) -> Unit,
) {
    private val cm = context.getSystemService(CameraManager::class.java)
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sensorDeg = 0
    @Volatile private var ended = false
    private var started = false
    private val busy = AtomicBoolean(false)
    private var argb = IntArray(0)
    private var raw: Bitmap? = null
    private var out: Bitmap? = null

    @SuppressLint("MissingPermission") // the callers start the cabin camera only with the permission; a refusal lands in fail()
    fun start() {
        try {
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: return fail("no front camera")
            val info = cm.getCameraCharacteristics(id)
            sensorDeg = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val size = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.minByOrNull { abs(it.width - W) + abs(it.height - H) } ?: return fail("no picture sizes")
            val t = HandlerThread("front-direct").also { it.start(); thread = it }
            val h = Handler(t.looper)
            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
            r.setOnImageAvailableListener({ onImage(it) }, h)
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (ended) { d.close(); return }
                    device = d
                    openSession(d, r, h)
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); fail("taken by another camera user") }
                override fun onError(d: CameraDevice, error: Int) { d.close(); fail(when (error) {
                    ERROR_CAMERA_IN_USE -> "in use by another app"
                    ERROR_MAX_CAMERAS_IN_USE -> "Android allows no second open camera"
                    ERROR_CAMERA_DISABLED -> "disabled by a device policy"
                    ERROR_CAMERA_DEVICE -> "device error"
                    ERROR_CAMERA_SERVICE -> "camera service error"
                    else -> "error $error"
                }) }
            }, main)
            AppLog.event("camera direct: opening front $id at $size, sensor $sensorDeg°")
        } catch (e: Exception) { fail(e.message ?: e.javaClass.simpleName) }
    }

    @Suppress("DEPRECATION") // the plain list of surfaces works on every Android version we support
    private fun openSession(d: CameraDevice, r: ImageReader, h: Handler) {
        try {
            d.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (ended) return
                    session = s
                    try {
                        s.setRepeatingRequest(d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(r.surface) }.build(), null, h)
                    } catch (e: Exception) { fail(e.message ?: e.javaClass.simpleName) }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = fail("session refused")
            }, main)
        } catch (e: Exception) { fail(e.message ?: e.javaClass.simpleName) }
    }

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            if (ended) return
            // The first picture is the proof that both cameras really run.
            if (!started) { started = true; main.post { if (!ended) onRunning() } }
            if (!wants() || !busy.compareAndSet(false, true)) return
            val bmp = try { upright(img) } catch (e: Throwable) { busy.set(false); throw e }
            try { frameExec.execute { try { if (!ended) onFrame(bmp) } finally { busy.set(false) } } }
            catch (e: Exception) { busy.set(false); throw e }
        } catch (e: Exception) {
            if (!ended) AppLog.error("camera direct: frame", e)
        } finally { try { img.close() } catch (_: Exception) {} }
    }

    private fun upright(img: Image): Bitmap {
        val w = img.width; val h = img.height
        if (argb.size != w * h) argb = IntArray(w * h)
        val (y, u, v) = img.planes
        yuvToArgb(y.buffer, y.rowStride, u.buffer, v.buffer, u.rowStride, u.pixelStride, w, h, argb)
        val src = raw?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { raw = it }
        src.setPixels(argb, 0, w, 0, 0, w, h)
        val deg = frontRotation(sensorDeg, rotation())
        if (deg == 0) return src
        val ow = if (deg % 180 == 90) h else w; val oh = if (deg % 180 == 90) w else h
        val dst = out?.takeIf { it.width == ow && it.height == oh } ?: Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888).also { out = it }
        val m = Matrix()
        m.postTranslate(-w / 2f, -h / 2f); m.postRotate(deg.toFloat()); m.postTranslate(ow / 2f, oh / 2f)
        Canvas(dst).drawBitmap(src, m, null)
        return dst
    }

    private fun fail(why: String) {
        if (ended) return
        AppLog.event("camera direct: front camera not available beside the rear one: $why")
        stop()
        main.post { onFailed(why) }
    }

    fun stop() {
        ended = true
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        val r = reader; val t = thread
        session = null; device = null; reader = null; thread = null
        // Close the reader on its own thread, so no frame is being read from it.
        if (t != null) { Handler(t.looper).post { try { r?.close() } catch (_: Exception) {} }; t.quitSafely() }
    }

    companion object {
        private const val W = 640
        private const val H = 480

        /** Clockwise turn that makes a front camera frame upright, for a Surface.ROTATION_* value. */
        fun frontRotation(sensorDeg: Int, surfaceRotation: Int): Int = (sensorDeg + surfaceRotation * 90) % 360

        /** YUV_420_888 (any plane layout) to ARGB pixels, full-range BT.601. */
        fun yuvToArgb(y: ByteBuffer, yRow: Int, u: ByteBuffer, v: ByteBuffer, uvRow: Int, uvStep: Int, w: Int, h: Int, out: IntArray) {
            var i = 0
            for (r in 0 until h) {
                val yo = r * yRow; val co = (r shr 1) * uvRow
                for (c in 0 until w) {
                    val yy = y.get(yo + c).toInt() and 0xFF
                    val k = co + (c shr 1) * uvStep
                    val cb = (u.get(k).toInt() and 0xFF) - 128
                    val cr = (v.get(k).toInt() and 0xFF) - 128
                    val red = (yy + ((359 * cr) shr 8)).coerceIn(0, 255)
                    val green = (yy - ((88 * cb + 183 * cr) shr 8)).coerceIn(0, 255)
                    val blue = (yy + ((454 * cb) shr 8)).coerceIn(0, 255)
                    out[i++] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                }
            }
        }
    }
}
