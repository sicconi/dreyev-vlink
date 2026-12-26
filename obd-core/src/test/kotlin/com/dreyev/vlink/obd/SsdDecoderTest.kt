package com.dreyev.vlink.obd

import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals

class SsdDecoderTest {
    @Test
    fun decodesBoxesAndRemovesOverlaps() {
        // Three anchors (x, y, w, h); 3 classes, only class 2 ("car") wanted.
        val anchors = floatArrayOf(0.5f, 0.5f, 0.2f, 0.2f, 0.52f, 0.5f, 0.2f, 0.2f, 0.2f, 0.8f, 0.1f, 0.1f)
        val boxes = floatArrayOf(
            0f, 0f, 0f, 0f,                         // exactly the anchor
            0f, -0.1f, 0f, 0f,                      // same car seen by the next anchor (moved back onto it)
            0.5f, 0.5f, ln(2f), ln(2f),             // shifted by half a size, twice as big
        )
        val scores = floatArrayOf(
            0.9f, 0f, 0.6f,     // best class 0 (person) is not wanted: car 0.6 counts
            0f, 0f, 0.5f,
            0f, 0.95f, 0.8f,    // bicycle unwanted; car 0.8
        )
        val d = SsdDecoder.decode(boxes, scores, anchors, 3, intArrayOf(2), 0.35f, 10)
        assertEquals(2, d.size)
        val far = d[0]
        assertEquals(0.8f, far.score)
        assertEquals(0.15f, far.xmin, 1e-4f); assertEquals(0.35f, far.xmax, 1e-4f)
        assertEquals(0.75f, far.ymin, 1e-4f); assertEquals(0.95f, far.ymax, 1e-4f)
        val near = d[1]
        assertEquals(0.6f, near.score); assertEquals(0.4f, near.xmin, 1e-4f); assertEquals(0.6f, near.ymax, 1e-4f)
        // Threshold above every car score: nothing.
        assertEquals(0, SsdDecoder.decode(boxes, scores, anchors, 3, intArrayOf(2), 0.85f, 10).size)
    }
}
