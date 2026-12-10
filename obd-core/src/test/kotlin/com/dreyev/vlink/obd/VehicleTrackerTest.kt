package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleTrackerTest {
    private val f = 500f   // focal length, px
    private val imgH = 480f

    /** A car's rear view at [d] meters, centered at x = 320, as the camera would see it. */
    private fun carAt(d: Float, cx: Float = 320f): VisionBox {
        val w = f * 1.85f / d; val h = f * 1.55f / d
        return VisionBox(cx - w / 2, 240f - h / 2, cx + w / 2, 240f + h / 2, "car", 0.8f)
    }

    @Test fun distanceFromARearView() {
        assertEquals(20f, VehicleTracker.distance(carAt(20f), f, imgH)!!, 0.1f)
    }

    @Test fun angledViewUsesTheHeight() {
        // Same distance, but the side shows: the box is twice as wide.
        val b = carAt(20f).let { it.copy(right = it.right + it.width) }
        assertEquals(20f, VehicleTracker.distance(b, f, imgH)!!, 0.1f)
    }

    @Test fun closingCarGetsTheRightTtc() {
        // Closing at 10 m/s from 40 m: after 1 s the gap is 30 m, so TTC = 3 s.
        val tr = VehicleTracker()
        var last: TrackedVehicle? = null
        for (i in 0..15) {
            val t = i * 66L
            last = tr.update(listOf(carAt(40f - 10f * t / 1000f)), t, f, imgH).single()
        }
        val v = assertNotNull(last)
        assertEquals(1, v.id)
        val ttc = assertNotNull(v.ttcS)
        // A log-slope fit over the window averages the rate, so allow some slack.
        assertTrue(ttc in 2.7f..3.7f, "ttc $ttc")
        assertTrue(v.distanceM!! in 29f..33f, "dist ${v.distanceM}")
    }

    @Test fun steadyCarHasNoTtc() {
        val tr = VehicleTracker()
        var last: TrackedVehicle? = null
        for (i in 0..15) last = tr.update(listOf(carAt(25f)), i * 66L, f, imgH).single()
        assertNull(last!!.ttcS)
    }

    @Test fun twoCarsKeepTheirIds() {
        val tr = VehicleTracker()
        tr.update(listOf(carAt(20f, 150f), carAt(30f, 480f)), 0, f, imgH)
        val r = tr.update(listOf(carAt(30f, 482f), carAt(20f, 152f)), 66, f, imgH)
        assertEquals(setOf(1, 2), r.map { it.id }.toSet())
        assertEquals(1, r.first { it.box.left < 300 }.id)
    }

    @Test fun labelFollowsTheMostConfidentClass() {
        // A motorcycle recognized up close, then called a car (weakly) for a few frames.
        val tr = VehicleTracker()
        val moto = VisionBox(300f, 200f, 340f, 280f, "motorcycle", 0.8f)
        var last: TrackedVehicle? = null
        for (i in 0..4) last = tr.update(listOf(moto), i * 66L, f, imgH).single()
        for (i in 5..8) last = tr.update(listOf(moto.copy(label = "car", score = 0.45f)), i * 66L, f, imgH).single()
        assertEquals("motorcycle", last!!.box.label)
    }

    @Test fun personDistanceUsesHeight() {
        val h = f * 1.7f / 15f
        val b = VisionBox(300f, 200f, 300f + h * 0.4f, 200f + h, "person", 0.7f)
        assertEquals(15f, VehicleTracker.distance(b, f, imgH)!!, 0.1f)
    }

    @Test fun signsHaveNoTtc() {
        val tr = VehicleTracker()
        var last: TrackedVehicle? = null
        for (i in 0..15) {
            val d = 40f - 10f * i * 66 / 1000f
            val s = f * 0.76f / d
            last = tr.update(listOf(VisionBox(400f, 100f, 400f + s, 100f + s, "stop sign", 0.8f)), i * 66L, f, imgH).single()
        }
        assertNull(last!!.ttcS)
        assertEquals(ObjectGroup.SIGN, last.group)
    }
}
