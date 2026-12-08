package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CutInEstimatorTest {
    /** A straight lane 360 px wide at every row (3.6 m → 100 px per meter), lines at x = 100 and 460. */
    private val lanes = LaneResult(100f, 400f, LaneLine(100f, 100f), LaneLine(460f, 460f), 50f, 0f, 360f)

    private fun car(id: Int, left: Float) =
        TrackedVehicle(id, VisionBox(left, 250f, left + 120f, 330f, "car", 0.8f), 15f, null, 10)

    @Test fun carMovingTowardOurLaneGetsATimeToEnter() {
        val est = CutInEstimator()
        var r: Map<Int, CutInEstimator.CutIn> = emptyMap()
        // Right of our lane, 1.5 m away (150 px), moving left at 1 m/s (100 px/s).
        for (i in 0..15) {
            val t = i * 66L
            r = est.update(listOf(car(7, 460f + 150f - 100f * t / 1000f)), lanes, t)
        }
        val c = assertNotNull(r[7])
        assertEquals(1f, c.speedMs, 0.1f)
        assertTrue(c.enterS in 0.4f..0.7f, "enter ${c.enterS}")   // ~0.5 m left at the end, 1 m/s
    }

    @Test fun carHoldingItsLaneIsNotACutIn() {
        val est = CutInEstimator()
        var r: Map<Int, CutInEstimator.CutIn> = emptyMap()
        for (i in 0..15) r = est.update(listOf(car(3, 600f)), lanes, i * 66L)
        assertNull(r[3])
    }

    @Test fun carMovingAwayIsNotACutIn() {
        val est = CutInEstimator()
        var r: Map<Int, CutInEstimator.CutIn> = emptyMap()
        // Left of our lane, drifting further left.
        for (i in 0..15) { val t = i * 66L; r = est.update(listOf(car(4, 100f - 120f - 50f - 100f * t / 1000f)), lanes, t) }
        assertNull(r[4])
    }

    @Test fun noLaneNoWarning() {
        val est = CutInEstimator()
        var r: Map<Int, CutInEstimator.CutIn> = emptyMap()
        for (i in 0..15) { val t = i * 66L; r = est.update(listOf(car(5, 600f - 100f * t / 1000f)), null, t) }
        assertTrue(r.isEmpty())
    }
}
