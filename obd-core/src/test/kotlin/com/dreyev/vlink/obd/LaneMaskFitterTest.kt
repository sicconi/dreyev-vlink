package com.dreyev.vlink.obd

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LaneMaskFitterTest {
    private val w = 640
    private val h = 360
    private val hz = 160f   // horizon row

    /** Lane markings as the model would mark them: [xs] are the x at the bottom row; [bend] curves them. */
    private fun mask(xs: List<Float>, bend: Float = 0f, dashed: Boolean = false): BooleanArray {
        val m = BooleanArray(w * h)
        for (y in (hz + 4).toInt() until h) {
            if (dashed && (y / 15) % 2 == 0) continue
            val k = (y - hz) / (h - 1 - hz)
            for (bx in xs) {
                val cx = 320f + (bx - 320f) * k + bend * (1 - k) * (1 - k)
                val half = 1.5f + 3f * k
                for (x in (cx - half).toInt()..(cx + half).toInt()) if (x in 0 until w) m[y * w + x] = true
            }
        }
        return m
    }

    private fun run(m: BooleanArray, f: LaneMaskFitter = LaneMaskFitter(), n: Int = 4): LaneResult {
        var r: LaneResult? = null
        repeat(n) { r = f.update(m, w, h) }
        return r!!
    }

    @Test fun straightLaneCentered() {
        val r = run(mask(listOf(-400f, 40f, 600f, 1040f)))   // our lane 40..600, plus the next lanes
        val l = assertNotNull(r.left); val rt = assertNotNull(r.right)
        assertTrue(abs(r.xAt(l, h - 1f) - 40f) < 10f, "left ${r.xAt(l, h - 1f)}")
        assertTrue(abs(r.xAt(rt, h - 1f) - 600f) < 10f, "right ${r.xAt(rt, h - 1f)}")
        assertEquals(0f, r.offsetM!!, 0.2f)
        assertEquals(true, r.inLane(320f, 300f))
        assertEquals(false, r.inLane(-100f, 340f))
    }

    @Test fun followsACurve() {
        val r = run(mask(listOf(40f, 600f), bend = 160f))
        val l = assertNotNull(r.left); val rt = assertNotNull(r.right)
        // Up the image the lane bends right: check the line midway to the horizon.
        val y = 220f; val k = (y - hz) / (h - 1 - hz)
        val expL = 320f + (40f - 320f) * k + 160f * (1 - k) * (1 - k)
        assertTrue(abs(r.xAt(l, y) - expL) < 15f, "left at $y: ${r.xAt(l, y)} vs $expL")
        assertTrue(rt.curve!![2] != 0f)
    }

    @Test fun offsetRightOfCenter() {
        val r = run(mask(listOf(0f, 480f)))     // lane center 240, car at 320
        assertTrue(r.offsetM!! in 0.45f..0.75f, "offset ${r.offsetM}")   // 80 / 480 × 3.6 = 0.6
    }

    @Test fun dashedLineAndGuessedSide() {
        val f = LaneMaskFitter()
        run(mask(listOf(40f, 600f), dashed = true), f)
        val r = run(mask(listOf(40f)), f, n = LaneMaskFitter.KEEP + 2)
        val rt = assertNotNull(r.right)
        assertTrue(rt.inferred)
        assertTrue(abs(rt.xBottom - 600f) < 25f, "guessed ${rt.xBottom}")
    }

    @Test fun emptyMaskHasNoLane() {
        val r = run(BooleanArray(w * h))
        assertNull(r.left); assertNull(r.right); assertNull(r.offsetM)
    }

    @Test fun mappingIntoTheCameraFrame() {
        // The model's 640×360 is a centered crop of a 480×640 portrait frame: scale 0.75, rows from 185.
        val r = run(mask(listOf(40f, 600f)))
        val m = r.mapped(0.75f, 185f)
        val l = r.left!!; val ml = m.left!!
        assertEquals(r.xAt(l, 300f) * 0.75f, m.xAt(ml, 300f * 0.75f + 185f), 0.5f)
    }

    @Test fun noRoadBetweenTheLinesIsNoLane() {
        val f = LaneMaskFitter()
        val m = mask(listOf(160f, 480f))
        val noRoad = BooleanArray(w * h)
        var r: LaneResult? = null
        repeat(4) { r = f.update(m, w, h, noRoad) }
        assertNull(r!!.left); assertNull(r!!.right)
        val road = BooleanArray(w * h) { true }
        repeat(2) { r = f.update(m, w, h, road) }
        assertNotNull(r!!.left); assertNotNull(r!!.right)
    }

    @Test fun suddenWidthJumpKeepsTheSteadySide() {
        val f = LaneMaskFitter()
        run(mask(listOf(160f, 480f)), f)
        // The right line jumps far out (a curb or the next lane's line).
        val r = f.update(mask(listOf(160f, 630f)), w, h)
        assertTrue(abs(r.left!!.xBottom - 165f) < 20f, "left ${r.left!!.xBottom}")
        assertTrue(r.right!!.xBottom < 540f, "right ${r.right!!.xBottom}")
    }

    @Test fun shiftKeepsTheLinesInTheScene() {
        val f = LaneMaskFitter()
        val before = run(mask(listOf(160f, 480f)), f)
        val y = 300f
        val xl = before.xAt(before.left!!, y)
        f.shift(20f, h)
        // The same scene point is now 20 rows lower: the remembered line must say the same x there.
        val after = f.update(BooleanArray(w * h), w, h)
        assertEquals(xl, after.xAt(after.left!!, y + 20f), 1f)
    }
}
