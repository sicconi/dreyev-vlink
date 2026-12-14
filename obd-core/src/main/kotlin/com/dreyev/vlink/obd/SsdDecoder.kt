package com.dreyev.vlink.obd

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Turns the raw outputs of an SSD-style detector (EfficientDet-Lite) into boxes: the job
 * MediaPipe did for us on the CPU. Box encodings are (y, x, h, w) relative to fixed anchors
 * (x, y, w, h, from the model's metadata), sizes through exp(); scores are already 0..1.
 * Then non-maximum suppression across classes, as MediaPipe's object detector does.
 */
object SsdDecoder {
    /** A box in the model's input square, 0..1. */
    data class Det(val xmin: Float, val ymin: Float, val xmax: Float, val ymax: Float, val cls: Int, val score: Float)

    /**
     * [boxes]: n×4, [scores]: n×[numClasses], [anchors]: n×4 (x, y, w, h). Only [classes] are
     * considered. Returns at most [maxResults] boxes, best first.
     */
    fun decode(
        boxes: FloatArray, scores: FloatArray, anchors: FloatArray, numClasses: Int, classes: IntArray,
        minScore: Float, maxResults: Int, iou: Float = NMS_IOU,
    ): List<Det> {
        val n = anchors.size / 4
        val cand = ArrayList<Det>()
        for (i in 0 until n) {
            var best = -1; var bs = minScore
            val o = i * numClasses
            for (c in classes) { val s = scores[o + c]; if (s >= bs) { bs = s; best = c } }
            if (best < 0) continue
            val ax = anchors[4 * i]; val ay = anchors[4 * i + 1]; val aw = anchors[4 * i + 2]; val ah = anchors[4 * i + 3]
            val yc = boxes[4 * i] * ah + ay
            val xc = boxes[4 * i + 1] * aw + ax
            val h = exp(boxes[4 * i + 2]) * ah
            val w = exp(boxes[4 * i + 3]) * aw
            if (!(w > 0f && h > 0f) || w.isInfinite() || h.isInfinite()) continue
            cand += Det(xc - w / 2, yc - h / 2, xc + w / 2, yc + h / 2, best, bs)
        }
        cand.sortByDescending { it.score }
        val out = ArrayList<Det>()
        for (d in cand) {
            if (out.size >= maxResults) break
            if (out.none { overlap(it, d) > iou }) out += d
        }
        return out
    }

    fun overlap(a: Det, b: Det): Float {
        val iw = min(a.xmax, b.xmax) - max(a.xmin, b.xmin)
        val ih = min(a.ymax, b.ymax) - max(a.ymin, b.ymin)
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val union = (a.xmax - a.xmin) * (a.ymax - a.ymin) + (b.xmax - b.xmin) * (b.ymax - b.ymin) - inter
        return if (union > 0f) inter / union else 0f
    }

    const val NMS_IOU = 0.3f
}
