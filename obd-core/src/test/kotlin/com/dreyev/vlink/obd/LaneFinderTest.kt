package com.dreyev.vlink.obd

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LaneFinderTest {
    private val w = 320
    private val h = 240
    private val vx = 160f        // vanishing point
    private val vy = 108f        // = 0.45 h

    /**
     * A road frame: gray asphalt below the horizon, brighter sky above, and lane markings that
     * meet at the vanishing point. [lx]/[rx] are the markings' x at the bottom row; [dashed] leaves gaps.
     */
    private fun road(lx: Float, rx: Float, dashed: Boolean = false, carBox: IntArray? = null, seed: Int = 1): IntArray {
        val rnd = java.util.Random(seed.toLong())
        val img = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            img[y * w + x] = if (y < vy) 170 else 75 + rnd.nextInt(16)
        }
        for (y in vy.toInt() + 2 until h) {
            val k = (y - vy) / (h - 1 - vy)
            if (dashed && ((y / 12) % 2 == 0)) continue
            for (bx in listOf(lx, rx)) {
                val cx = vx + (bx - vx) * k
                val half = 0.018f * w * k
                for (x in (cx - half).toInt()..(cx + half).toInt()) if (x in 0 until w) img[y * w + x] = 215
            }
        }
        carBox?.let { (l, t, r, b) -> for (y in t until b) for (x in l until r) img[y * w + x] = if ((x + y) % 7 == 0) 230 else 40 }
        return img
    }

    private fun run(img: IntArray, frames: Int = 6, f: LaneFinder = LaneFinder()): LaneResult {
        var r: LaneResult? = null
        repeat(frames) { r = f.update(img, w, h) }
        return r!!
    }

    @Test fun findsBothLinesCentered() {
        val r = run(road(20f, 300f))
        val l = assertNotNull(r.left); val rt = assertNotNull(r.right)
        val yb = h - 1f
        assertTrue(abs(r.xAt(l, yb) - 20f) < 8f, "left ${r.xAt(l, yb)}")
        assertTrue(abs(r.xAt(rt, yb) - 300f) < 8f, "right ${r.xAt(rt, yb)}")
        assertEquals(0f, r.offsetM!!, 0.15f)
    }

    @Test fun offsetWhenTheCarIsRightOfCenter() {
        // Lane center at 120 px at the bottom, car (image center) at 160: right of center.
        val r = run(road(0f, 240f))
        val off = assertNotNull(r.offsetM)
        assertTrue(off in 0.45f..0.75f, "offset $off")   // 40 / 240 × 3.6 = 0.6 m
    }

    @Test fun dashedLinesAndACarStillWork() {
        val r = run(road(20f, 300f, dashed = true, carBox = intArrayOf(130, 120, 190, 160)))
        assertNotNull(r.left); assertNotNull(r.right)
        assertEquals(true, r.inLane(160f, 160f))
        assertEquals(false, r.inLane(5f, 230f))
    }

    @Test fun plainRoadHasNoLane() {
        val img = IntArray(w * h) { if (it / w < vy) 170 else 80 }
        val r = run(img)
        assertNull(r.left); assertNull(r.right); assertNull(r.offsetM)
        assertNull(r.inLane(160f, 200f))
    }

    @Test fun missingLineIsGuessedFromTheLastWidth() {
        val f = LaneFinder()
        run(road(20f, 300f), f = f)
        // Right marking gone (worn) for a few frames.
        val img = road(20f, 2000f)
        var r: LaneResult? = null
        repeat(12) { r = f.update(img, w, h) }
        val rt = assertNotNull(r!!.right)
        assertTrue(rt.inferred)
        assertTrue(abs(rt.xBottom - 300f) < 15f, "guessed ${rt.xBottom}")
    }
}
