package com.dreyev.vlink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import com.dreyev.vlink.obd.LaneMaskFitter
import com.dreyev.vlink.obd.LaneResult
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Lane lines and drivable road from TwinLiteNet (MIT code, ~0.4 M parameters), converted to
 * LiteRT. It takes a 640×360 RGB picture and marks, per pixel, lane markings and drivable road.
 * [LaneMaskFitter] turns the marking mask into the two lines of our lane.
 * Note: the published weights were trained on BDD100K (non-commercial license): fine for
 * testing, a product needs retraining on licensed data.
 * One thread only (the detector's lane thread): the GPU delegate is bound to it.
 */
class LaneModel(private val context: Context) {
    class Result(
        val lanes: LaneResult,
        /** Model's view, 320×180: lane markings yellow, drivable road faint blue. */
        val overlay: Bitmap,
        /** Where [overlay] sits in the camera frame. */
        val rect: RectF,
        val ms: Int,
    )

    /** One piece of the model with its own interpreter (and GPU delegate when on the GPU). */
    private class Part(val interp: Interpreter, val delegate: GpuDelegate?) {
        val ins = (0 until interp.inputTensorCount).map { interp.getInputTensor(it).name() }
        val outs = (0 until interp.outputTensorCount).map { interp.getOutputTensor(it).name() }
    }
    private var parts: List<Part> = emptyList()
    /** Buffers for the tensors passed between parts and the final outputs, by tensor name. */
    private val bufs = HashMap<String, ByteBuffer>()
    private var loadedGpu: Boolean? = null
    /** "GPU", "CPU", or "CPU (no GPU)". */
    var processor = "CPU"; private set
    /** Why the GPU couldn't be used, shown on the page. */
    var gpuError: String? = null; private set
    private val fitter = LaneMaskFitter()
    private val input = ByteBuffer.allocateDirect(4 * W * H * 3).order(ByteOrder.nativeOrder())
    private var laneName = "lanes"
    private var roadName = "drivable"
    /** Outputs 1×360×640×2 (channel last, the GPU-friendly file) rather than 1×2×360×640. */
    private var channelLast = true
    private val px = IntArray(W * H)
    private val inF = FloatArray(W * H * 3)
    private val outF = FloatArray(2 * W * H)
    private val laneMask = BooleanArray(W * H)
    private val roadMask = BooleanArray(W * H)
    private val overlayPx = IntArray(OW * OH)
    /**
     * Top row of the model's 16:9 window in the (taller) camera frame. It follows the horizon,
     * so the road sits where the model expects it even when the camera aims a bit high or low.
     */
    private var cropTop: Float? = null
    private var cropFrame = 0 to 0
    private var unseen = 0

    private fun map(name: String): java.nio.MappedByteBuffer {
        val fd = context.assets.openFd(name)
        return FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }

    /**
     * The model comes in three parts (tools/lane-model/split.py): encoder, attention, decoder.
     * The GPU can't run the attention block, so on the GPU setting the encoder and decoder run
     * on the GPU and the attention block on the CPU.
     */
    private fun load(gpu: Boolean) {
        close()
        gpuError = null
        fun cpu(m: java.nio.MappedByteBuffer) = Part(Interpreter(m, Interpreter.Options().setNumThreads(4).setUseXNNPACK(true)), null)
        val (ma, mb, mc) = MODELS.map { map(it) }
        val a: Part; val c: Part
        if (gpu) {
            val g = gpuPart(ma, null)
            if (g != null) {
                a = g.first
                c = gpuPart(mc, g.second)?.first ?: run { processor += ", decoder on CPU"; cpu(mc) }
            } else { processor = "CPU (no GPU)"; a = cpu(ma); c = cpu(mc) }
        } else { processor = "CPU"; a = cpu(ma); c = cpu(mc) }
        parts = listOf(a, cpu(mb), c)
        bufs.clear()
        for (p in parts) for (k in 0 until p.interp.outputTensorCount) {
            val t = p.interp.getOutputTensor(k)
            bufs[t.name()] = ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
        }
        val last = parts.last()
        laneName = last.outs.firstOrNull { it.contains("lane", ignoreCase = true) } ?: last.outs.last()
        roadName = last.outs.firstOrNull { it != laneName } ?: last.outs.first()
        channelLast = last.interp.getOutputTensor(0).shape().last() == 2
        loadedGpu = gpu
        fitter.reset()
        AppLog.event("lanes: TwinLiteNet on $processor (parts ${parts.joinToString { "${it.ins} -> ${it.outs}" }})")
    }

    /**
     * A part on the GPU: the phone's recommended settings first, then OpenCL, then OpenGL (the
     * compatibility list is conservative, and some drivers fail one backend but not the other).
     * [only] repeats the backend that worked for an earlier part. Returns the part and its backend.
     */
    private fun gpuPart(model: java.nio.MappedByteBuffer, only: String?): Pair<Part, String>? {
        val tries = ArrayList<Pair<String, () -> GpuDelegate>>()
        val compat = try { CompatibilityList() } catch (e: Throwable) { gpuError = "GPU library: ${e.message ?: e.javaClass.simpleName}"; AppLog.error("lanes: GPU library", e); return null }
        if (compat.isDelegateSupportedOnThisDevice) tries += "recommended" to { GpuDelegate(compat.bestOptionsForThisDevice) }
        val base = { b: GpuDelegateFactory.Options.GpuBackend -> GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true).setForceBackend(b)) }
        tries += "OpenCL" to { base(GpuDelegateFactory.Options.GpuBackend.OPENCL) }
        tries += "OpenGL" to { base(GpuDelegateFactory.Options.GpuBackend.OPENGL) }
        val errs = ArrayList<String>()
        if (!compat.isDelegateSupportedOnThisDevice && only == null) errs += "not on the compatibility list"
        for ((name, make) in tries) {
            if (only != null && name != only) continue
            var d: GpuDelegate? = null
            try {
                d = make()
                val i = Interpreter(model, Interpreter.Options().addDelegate(d))
                if (only == null) processor = if (name == "recommended") "GPU" else "GPU ($name)"
                return Part(i, d) to name
            } catch (e: Throwable) {
                d?.close()
                errs += "$name: ${(e.message ?: e.javaClass.simpleName).lineSequence().first().take(60)}"
                AppLog.error("lanes: GPU ($name) failed", e)
            }
        }
        // The exception only says "Failed to apply delegate"; the driver logs the real reason
        // (which layer, which limit). An app may read its own log lines.
        val why = gpuLogLines()
        why.forEach { AppLog.event("lanes: GPU log: $it") }
        val reason = why.lastOrNull { it.contains("Init", true) || it.contains("not supported", true) || it.contains("unsupported", true) || it.contains("error", true) }
        gpuError = reason?.substringAfter(": ")?.take(220) ?: errs.joinToString("; ")
        AppLog.event("lanes: GPU not available for a part, using the CPU ($gpuError)")
        return null
    }

    /** Our own process's recent LiteRT / GPU delegate log lines. */
    private fun gpuLogLines(): List<String> = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "brief", "-t", "400", "--pid=${android.os.Process.myPid()}").redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().use { it.readLines() }
        p.destroy()
        lines.filter { l -> listOf("tflite", "TfLite", "GpuDelegate", "gpu", "OpenCL", "OpenGL").any { l.contains(it) } }
            .map { it.trim() }.distinct().takeLast(12)
    } catch (e: Exception) { listOf("log not readable: ${e.message}") }

    /** Lane lines for an upright camera frame [bmp]. */
    fun run(bmp: Bitmap, gpu: Boolean): Result {
        if (parts.isEmpty() || loadedGpu != gpu) load(gpu)
        val t0 = SystemClock.uptimeMillis()
        // Centered 16:9 crop of the frame, scaled to the model's 640×360.
        val cropH = minOf(bmp.height, bmp.width * H / W)
        val maxTop = (bmp.height - cropH).toFloat()
        if (cropTop == null || cropFrame != bmp.width to bmp.height) { cropTop = maxTop / 2; cropFrame = bmp.width to bmp.height }
        val top = cropTop!!.toInt().coerceIn(0, maxTop.toInt())
        val crop = Bitmap.createBitmap(bmp, 0, top, bmp.width, cropH)
        val scaled = Bitmap.createScaledBitmap(crop, W, H, true)
        scaled.getPixels(px, 0, W, 0, 0, W, H)
        if (scaled !== crop) scaled.recycle()
        if (crop !== bmp) crop.recycle()
        // Fill a plain array, then copy it in one go (per-value ByteBuffer calls are ~10x slower).
        var j = 0
        for (c in px) {
            inF[j++] = ((c shr 16) and 0xFF) * INV255; inF[j++] = ((c shr 8) and 0xFF) * INV255; inF[j++] = (c and 0xFF) * INV255
        }
        input.rewind(); input.asFloatBuffer().put(inF)
        input.rewind()
        // Each part reads the image or earlier parts' outputs by tensor name.
        for (p in parts) {
            val ins = Array<Any>(p.ins.size) { k -> (bufs[p.ins[k]] ?: input).also { it.rewind() } }
            val outs = HashMap<Int, Any>()
            p.outs.forEachIndexed { k, n -> outs[k] = bufs.getValue(n).also { it.rewind() } }
            p.interp.runForMultipleInputsOutputs(ins, outs)
        }
        // Two channels per pixel: channel 1 > channel 0 means "yes".
        val lane = bufs.getValue(laneName)
        val road = bufs.getValue(roadName)
        // The interpreter leaves each buffer's position at its end: rewind, or the float view is empty.
        lane.rewind(); road.rewind()
        decide(lane.asFloatBuffer(), laneMask); decide(road.asFloatBuffer(), roadMask)
        val k = bmp.width / W.toFloat()
        val lanes = fitter.update(laneMask, W, H, roadMask).mapped(k, top.toFloat())
        follow(top.toFloat(), maxTop, cropH, bmp.height)
        for (y in 0 until OH) for (x in 0 until OW) {
            val i = (y * 2) * W + x * 2
            overlayPx[y * OW + x] = when {
                laneMask[i] || laneMask[i + 1] -> 0xA0FFE066.toInt()
                roadMask[i] -> 0x1E3DA5FF
                else -> 0
            }
        }
        val overlay = Bitmap.createBitmap(overlayPx, OW, OH, Bitmap.Config.ARGB_8888)
        return Result(lanes, overlay, RectF(0f, top.toFloat(), bmp.width.toFloat(), (top + cropH).toFloat()), (SystemClock.uptimeMillis() - t0).toInt())
    }

    /**
     * Moves the window so the horizon sits at [HORIZON] of its height, a little each run. The
     * horizon comes from where the lane lines meet when both are seen, else from the far edge of
     * the drivable road (which the model finds even when it can't find the lines); with neither
     * for a while the window drifts back to the middle.
     */
    private fun follow(top: Float, maxTop: Float, cropH: Int, frameH: Int) {
        if (maxTop <= 0f) return
        val roadHz = roadHorizon()
        val step = when {
            fitter.bothSeen -> { unseen = 0; (fitter.horizonFrac - HORIZON) * cropH * 0.3f }
            roadHz != null -> { unseen = 0; (roadHz - HORIZON) * cropH * 0.15f }
            ++unseen > 15 -> (maxTop / 2 - top) * 0.1f
            else -> 0f
        }
        val cap = frameH * 0.02f
        val newTop = (top + step.coerceIn(-cap, cap)).coerceIn(0f, maxTop)
        val moved = newTop - top
        if (kotlin.math.abs(moved) < 1f) return
        cropTop = newTop
        // The window moved down by [moved] frame rows: the scene moves up in the model's picture.
        fitter.shift(-moved * H / cropH, H)
    }

    /** The first row (share of height) from the top where the road fills part of the middle. */
    private fun roadHorizon(): Float? {
        val x0 = W / 4; val x1 = W * 3 / 4
        var run = 0
        for (y in (H * 0.15f).toInt() until (H * 0.85f).toInt()) {
            var n = 0
            for (x in x0 until x1 step 4) if (roadMask[y * W + x]) n++
            // Three rows in a row with road on 8 %+ of the middle: the road's far edge.
            if (n >= (x1 - x0) / 4 * 0.08f) { if (++run == 3) return (y - 2) / H.toFloat() } else run = 0
        }
        return null
    }

    private fun decide(f: java.nio.FloatBuffer, out: BooleanArray) {
        val n = W * H
        f.get(outF)
        if (channelLast) for (i in 0 until n) out[i] = outF[2 * i + 1] > outF[2 * i]
        else for (i in 0 until n) out[i] = outF[n + i] > outF[i]
    }

    fun reset() { fitter.reset(); cropTop = null; unseen = 0 }

    fun close() {
        parts.forEach { it.interp.close(); it.delegate?.close() }
        parts = emptyList()
        loadedGpu = null
    }

    companion object {
        val MODELS = listOf("twinlite_lanes_a.tflite", "twinlite_lanes_b.tflite", "twinlite_lanes_c.tflite")
        const val W = 640
        const val H = 360
        const val OW = 320
        const val OH = 180
        /** Where the model expects the horizon: share of its picture height from the top (dashcam-like). */
        const val HORIZON = 0.45f
        private const val INV255 = 1f / 255f
    }
}
