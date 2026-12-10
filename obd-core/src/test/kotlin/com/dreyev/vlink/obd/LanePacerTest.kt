package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LanePacerTest {
    private fun straight(dx: Float = 0f) =
        LaneResult(100f, 400f, LaneLine(250f + dx, 100f + dx), LaneLine(390f + dx, 460f + dx), 50f, 0f, 360f)

    /** Both lines bow 60 px to the right at mid height (1/6 of the 360 px lane). */
    private fun bent(): LaneResult {
        fun bow(x0: Float, x1: Float): LaneLine {
            // x(y) = a + b·y + c·y² through (100, x0), (400, x1), and 60 px right of the chord at y = 250.
            val c = -60f / (150f * 150f)
            val b = (x1 - x0) / 300f - c * 500f
            val a = x0 - b * 100f - c * 10_000f
            return LaneLine(x0, x1, curve = floatArrayOf(a, b, c))
        }
        return LaneResult(100f, 400f, bow(250f, 100f), bow(390f, 460f), 50f, 0f, 360f)
    }

    @Test fun steadyStraightRunsSlow() {
        val p = LanePacer()
        for (i in 0..10) p.update(straight(), i * 330L)
        assertEquals(LanePacer.SLOW_MS, p.intervalMs)
        assertNull(p.reason)
    }

    @Test fun bendRunsFastThenHolds() {
        val p = LanePacer()
        p.update(straight(), 0)
        assertEquals(LanePacer.FAST_MS, p.update(bent(), 100))
        assertEquals("bend", p.reason)
        // Back on a straight (the lines moving back also counts): fast for the hold time, then slow.
        p.update(bent(), 200)
        assertEquals(LanePacer.FAST_MS, p.update(straight(), 1_000))
        assertEquals(LanePacer.FAST_MS, p.update(straight(), 2_500))
        assertEquals(LanePacer.SLOW_MS, p.update(straight(), 3_100))
    }

    @Test fun jumpingLinesRunFast() {
        val p = LanePacer()
        p.update(straight(), 0)
        p.update(straight(50f), 330)          // 50 px of a 360 px lane in one step
        assertEquals("unsteady", p.reason)
    }

    @Test fun smallWobbleStaysSlow() {
        val p = LanePacer()
        for (i in 0..10) p.update(straight(if (i % 2 == 0) 0f else 10f), i * 330L)
        assertNull(p.reason)
    }
}
