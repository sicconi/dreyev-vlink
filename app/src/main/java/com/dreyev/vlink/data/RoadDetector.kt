package com.dreyev.vlink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.dreyev.vlink.obd.SsdDecoder
import com.dreyev.vlink.obd.VisionBox
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * The vehicle detector (EfficientDet-Lite, float16) on the GPU through LiteRT, the runtime the
 * lane model already uses on the GPU without trouble. MediaPipe's own GPU path crashed on
 * several Samsung phones, so here MediaPipe is not used: the frame is letterboxed into the
 * model's square, and the anchors (taken from the model's metadata, assets *.anchors) and
 * overlap removal are done in [SsdDecoder].
 *
 * Throws from the constructor when the phone's GPU can't run the model. One thread only (the
 * GPU delegate is bound to the thread that made it).
 */
class RoadDetector(context: Context, accurate: Boolean, kinds: Collection<String>) : AutoCloseable {
    private val modelName = if (accurate) "efficientdet_lite2_fp16" else "efficientdet_lite0_fp16"
    val size = if (accurate) 448 else 320
    private val interp: Interpreter
    private val delegate: GpuDelegate
    /** "GPU" or "GPU (OpenCL)" etc. */
    val processor: String
    private val anchors: FloatArray
    private val numClasses: Int
    private val classes: IntArray
    private val labels: List<String>
    private val input = ByteBuffer.allocateDirect(4 * size * size * 3).order(ByteOrder.nativeOrder())
    private val boxOut: ByteBuffer
    private val scoreOut: ByteBuffer
    private val boxIdx: Int
    private val boxes: FloatArray
    private val scores: FloatArray
    private val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(square)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val px = IntArray(size * size)

    init {
        labels = context.assets.open("coco_labels.txt").bufferedReader().readLines()
        classes = kinds.mapNotNull { k -> labels.indexOf(k).takeIf { it >= 0 } }.toIntArray()
        // 4 big-endian floats per anchor (x, y, w, h), extracted from the model's metadata.
        anchors = context.assets.open("$modelName.anchors").use { it.readBytes() }.let { b ->
            val fb = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).asFloatBuffer()
            FloatArray(fb.remaining()).also { fb.get(it) }
        }
        val fd = context.assets.openFd("$modelName.tflite")
        val model = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        val compat = CompatibilityList()
        val tries = ArrayList<Pair<String, () -> GpuDelegate>>()
        if (compat.isDelegateSupportedOnThisDevice) tries += "GPU" to { GpuDelegate(compat.bestOptionsForThisDevice) }
        val base = { b: GpuDelegateFactory.Options.GpuBackend -> GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true).setForceBackend(b)) }
        tries += "GPU (OpenCL)" to { base(GpuDelegateFactory.Options.GpuBackend.OPENCL) }
        tries += "GPU (OpenGL)" to { base(GpuDelegateFactory.Options.GpuBackend.OPENGL) }
        var made: Triple<Interpreter, GpuDelegate, String>? = null
        val errs = ArrayList<String>()
        for ((name, make) in tries) {
            var d: GpuDelegate? = null
            try {
                d = make()
                made = Triple(Interpreter(model, Interpreter.Options().addDelegate(d)), d, name)
                break
            } catch (e: Throwable) {
                d?.close()
                errs += "$name: ${(e.message ?: e.javaClass.simpleName).lineSequence().first().take(60)}"
            }
        }
        val m = made ?: throw IllegalStateException("GPU can't run the detector (${errs.joinToString("; ")})")
        interp = m.first; delegate = m.second; processor = m.third
        // Outputs: scores n×90 and boxes n×4, in either order.
        val shape0 = interp.getOutputTensor(0).shape()
        boxIdx = if (shape0.last() == 4) 0 else 1
        val nBox = interp.getOutputTensor(boxIdx).shape()[1]
        numClasses = interp.getOutputTensor(1 - boxIdx).shape().last()
        require(nBox * 4 == anchors.size) { "anchors ${anchors.size / 4} vs model $nBox" }
        boxOut = ByteBuffer.allocateDirect(interp.getOutputTensor(boxIdx).numBytes()).order(ByteOrder.nativeOrder())
        scoreOut = ByteBuffer.allocateDirect(interp.getOutputTensor(1 - boxIdx).numBytes()).order(ByteOrder.nativeOrder())
        boxes = FloatArray(nBox * 4); scores = FloatArray(nBox * numClasses)
    }

    /** Vehicles (and people, bikes) in the upright frame [bmp], in its pixels. */
    fun detect(bmp: Bitmap, minScore: Float, maxResults: Int): List<VisionBox> {
        // Letterbox: whole frame, aspect kept, centered; the padding is mid-gray (0 after normalizing).
        val k = size / maxOf(bmp.width, bmp.height).toFloat()
        val ox = (size - bmp.width * k) / 2; val oy = (size - bmp.height * k) / 2
        square.eraseColor(0xFF808080.toInt())
        matrix.setScale(k, k); matrix.postTranslate(ox, oy)
        canvas.drawBitmap(bmp, matrix, paint)
        square.getPixels(px, 0, size, 0, 0, size, size)
        input.rewind()
        for (c in px) {
            input.putFloat((((c shr 16) and 0xFF) - 127.5f) / 127.5f)
            input.putFloat((((c shr 8) and 0xFF) - 127.5f) / 127.5f)
            input.putFloat(((c and 0xFF) - 127.5f) / 127.5f)
        }
        input.rewind(); boxOut.rewind(); scoreOut.rewind()
        interp.runForMultipleInputsOutputs(arrayOf<Any>(input), mapOf<Int, Any>(boxIdx to boxOut, (1 - boxIdx) to scoreOut))
        boxOut.rewind(); boxOut.asFloatBuffer().get(boxes)
        scoreOut.rewind(); scoreOut.asFloatBuffer().get(scores)
        val dets = SsdDecoder.decode(boxes, scores, anchors, numClasses, classes, minScore, maxResults)
        return dets.map { d ->
            VisionBox((d.xmin * size - ox) / k, (d.ymin * size - oy) / k, (d.xmax * size - ox) / k, (d.ymax * size - oy) / k, labels[d.cls], d.score)
        }
    }

    override fun close() {
        try { interp.close() } catch (_: Throwable) {}
        try { delegate.close() } catch (_: Throwable) {}
    }
}
