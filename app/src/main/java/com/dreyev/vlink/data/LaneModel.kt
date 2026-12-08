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

    private var interp: Interpreter? = null
    private var delegate: GpuDelegate? = null
    private var loadedGpu: Boolean? = null
    /** "GPU", "CPU", or "CPU (no GPU)". */
    var processor = "CPU"; private set
    /** Why the GPU couldn't be used, shown on the page. */
    var gpuError: String? = null; private set
    private val fitter = LaneMaskFitter()
    private val input = ByteBuffer.allocateDirect(4 * W * H * 3).order(ByteOrder.nativeOrder())
    private val outA = ByteBuffer.allocateDirect(4 * 2 * W * H).order(ByteOrder.nativeOrder())
    private val outB = ByteBuffer.allocateDirect(4 * 2 * W * H).order(ByteOrder.nativeOrder())
    private var laneOut = 1
    /** Outputs 1×360×640×2 (channel last, the GPU-friendly file) rather than 1×2×360×640. */
    private var channelLast = true
    private val px = IntArray(W * H)
    private val inF = FloatArray(W * H * 3)
    private val outF = FloatArray(2 * W * H)
    private val laneMask = BooleanArray(W * H)
    private val roadMask = BooleanArray(W * H)
    private val overlayPx = IntArray(OW * OH)

    private fun load(gpu: Boolean) {
        close()
        val fd = context.assets.openFd(MODEL)
        val model = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        fun cpu() = Interpreter(model, Interpreter.Options().setNumThreads(4).setUseXNNPACK(true))
        gpuError = null
        interp = if (gpu) gpuInterpreter(model) ?: run { processor = "CPU (no GPU)"; cpu() } else { processor = "CPU"; cpu() }
        val i = interp!!
        channelLast = i.getOutputTensor(0).shape().last() == 2
        laneOut = (0 until i.outputTensorCount).firstOrNull { i.getOutputTensor(it).name().contains("lane", ignoreCase = true) } ?: 1
        loadedGpu = gpu
        fitter.reset()
        AppLog.event("lanes: TwinLiteNet on $processor (outputs ${(0 until i.outputTensorCount).joinToString { i.getOutputTensor(it).name() }})")
    }

    /**
     * Tries the GPU: the phone's recommended settings first, then OpenCL, then OpenGL (the
     * compatibility list is conservative, and some drivers fail one backend but not the other).
     */
    private fun gpuInterpreter(model: java.nio.MappedByteBuffer): Interpreter? {
        val tries = ArrayList<Pair<String, () -> GpuDelegate>>()
        val compat = try { CompatibilityList() } catch (e: Throwable) { gpuError = "GPU library: ${e.message ?: e.javaClass.simpleName}"; AppLog.error("lanes: GPU library", e); return null }
        if (compat.isDelegateSupportedOnThisDevice) tries += "recommended" to { GpuDelegate(compat.bestOptionsForThisDevice) }
        val base = { b: GpuDelegateFactory.Options.GpuBackend -> GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true).setForceBackend(b)) }
        tries += "OpenCL" to { base(GpuDelegateFactory.Options.GpuBackend.OPENCL) }
        tries += "OpenGL" to { base(GpuDelegateFactory.Options.GpuBackend.OPENGL) }
        val errs = ArrayList<String>()
        if (!compat.isDelegateSupportedOnThisDevice) errs += "not on the compatibility list"
        for ((name, make) in tries) {
            var d: GpuDelegate? = null
            try {
                d = make()
                val i = Interpreter(model, Interpreter.Options().addDelegate(d))
                delegate = d
                processor = if (name == "recommended") "GPU" else "GPU ($name)"
                return i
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
        AppLog.event("lanes: GPU not available, using the CPU ($gpuError)")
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
        if (interp == null || loadedGpu != gpu) load(gpu)
        val t0 = SystemClock.uptimeMillis()
        // Centered 16:9 crop of the frame, scaled to the model's 640×360.
        val cropH = minOf(bmp.height, bmp.width * H / W)
        val top = (bmp.height - cropH) / 2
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
        input.rewind(); outA.rewind(); outB.rewind()
        interp!!.runForMultipleInputsOutputs(arrayOf<Any>(input), mapOf(0 to outA, 1 to outB))
        // Two channels per pixel: channel 1 > channel 0 means "yes".
        val lane = if (laneOut == 0) outA else outB
        val road = if (laneOut == 0) outB else outA
        // The interpreter leaves each buffer's position at its end: rewind, or the float view is empty.
        lane.rewind(); road.rewind()
        decide(lane.asFloatBuffer(), laneMask); decide(road.asFloatBuffer(), roadMask)
        val k = bmp.width / W.toFloat()
        val lanes = fitter.update(laneMask, W, H).mapped(k, top.toFloat())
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

    private fun decide(f: java.nio.FloatBuffer, out: BooleanArray) {
        val n = W * H
        f.get(outF)
        if (channelLast) for (i in 0 until n) out[i] = outF[2 * i + 1] > outF[2 * i]
        else for (i in 0 until n) out[i] = outF[n + i] > outF[i]
    }

    fun reset() { fitter.reset() }

    fun close() {
        interp?.close(); interp = null
        delegate?.close(); delegate = null
        loadedGpu = null
    }

    companion object {
        const val MODEL = "twinlite_lanes.tflite"
        const val W = 640
        const val H = 360
        const val OW = 320
        const val OH = 180
        private const val INV255 = 1f / 255f
    }
}
