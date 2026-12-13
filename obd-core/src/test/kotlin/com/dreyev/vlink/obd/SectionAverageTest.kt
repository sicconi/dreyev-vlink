package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SectionAverageTest {
    private fun drive(a: SectionAverage, from: Long, to: Long, kmh: Double) { var t = from; while (t <= to) { a.add(t, kmh); t += 500 } }

    @Test
    fun steadySpeedAveragesToItself() {
        val a = SectionAverage().apply { start(0, 110.0) }
        drive(a, 500, 600_000, 110.0)
        val s = a.status(600_000, 105.0, 8.0)
        assertEquals(110.0, s.avgKmh!!, 0.3)
        assertEquals(SectionAverage.Level.CLOSE, s.level)   // 113 threshold, within 3
        assertTrue(s.aheadS < 0, "time to spare")
    }

    @Test
    fun stopsCountAndFastStretchIsOver() {
        val a = SectionAverage().apply { start(0, 130.0) }
        drive(a, 500, 300_000, 130.0)       // 5 min fast
        val over = a.status(300_000, 105.0, 8.0)
        assertEquals(SectionAverage.Level.OVER, over.level)
        assertTrue(over.aheadS > 0)
        val recover = assertNotNull(over.recoverKmh)
        assertTrue(recover in 80.0..113.0, "recover $recover")
        drive(a, 300_500, 420_000, 0.0)     // 2 min stopped in traffic
        val after = a.status(420_000, 105.0, 8.0)
        assertTrue(after.avgKmh!! < 100, "avg ${after.avgKmh}")
        assertEquals(SectionAverage.Level.OK, after.level)
        a.stop(420_000)
        val final = a.status(999_000, 105.0, 8.0)
        assertEquals(after.avgKmh!!, final.avgKmh!!, 0.01)
    }

    @Test
    fun noAverageForTheFirstSeconds() {
        val a = SectionAverage().apply { start(0) }
        drive(a, 500, 5_000, 120.0)
        assertNull(a.status(5_000, 105.0, 8.0).avgKmh)
    }

    @Test
    fun keepsLastSpeedThroughShortGaps() {
        val a = SectionAverage().apply { start(0, 100.0) }
        drive(a, 500, 60_000, 100.0)
        a.add(63_000, null)
        a.add(64_000, 100.0)
        assertEquals(100.0, a.status(64_000, 105.0, 8.0).avgKmh!!, 0.5)
    }
}
