package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DriverMonitorTest {
    // The phone sits to the driver's right: looking at the road = head turned 25° left, 5° down.
    private val roadYaw = 25.0
    private val roadPitch = -5.0

    private fun run(
        m: DriverMonitor, fromMs: Long, toMs: Long, stepMs: Long = 100,
        f: (Long) -> FaceSample,
    ): DriverState {
        var s: DriverState? = null
        var t = fromMs
        while (t <= toMs) { s = m.add(f(t)); t += stepMs }
        return s!!
    }

    private fun road(t: Long, closed: Double = 0.05) = FaceSample(t, true, roadYaw, roadPitch, 0.0, 0.0, closed, 80.0)

    /** Normal driving: blink 0.15 s every 4 s. */
    private fun normal(t: Long) = road(t, if (t % 4000 < 150) 0.9 else 0.05)

    @Test
    fun attentiveDriverCalibratesAndStaysOnRoad() {
        val m = DriverMonitor()
        val s = run(m, 0, 70_000, f = ::normal)
        assertEquals(Attention.ATTENTIVE, s.attention)
        assertEquals(true, s.onRoad)
        val p = assertNotNull(s.perclos)
        assertTrue(p < 0.06, "perclos $p")
        val rate = assertNotNull(s.blinksPerMin)
        assertTrue(rate in 12.0..18.0, "blinks $rate")
        assertEquals(0, s.microsleeps5Min)
    }

    @Test
    fun longGlanceAtPhoneIsDistraction() {
        val events = mutableListOf<String>()
        val m = DriverMonitor { events += it }
        run(m, 0, 30_000, f = ::normal)
        // Looks down-right at the phone for 2.5 s (eyes partly lowered, not shut).
        val mid = run(m, 30_100, 32_600) { t -> FaceSample(t, true, roadYaw - 20, roadPitch - 25, 0.0, -5.0, 0.6, 80.0) }
        assertEquals(Attention.DISTRACTED, mid.attention)
        assertTrue(mid.glanceS >= 2.0)
        assertTrue(!mid.eyesClosed, "looking down is not eyes closed")
        val after = run(m, 32_700, 34_000, f = ::normal)
        assertEquals(Attention.DISTRACTED, after.attention, "stays flagged for a few seconds")
        assertTrue(events.any { it.startsWith("looked away") }, "$events")
        val later = run(m, 34_100, 40_000, f = ::normal)
        assertEquals(Attention.ATTENTIVE, later.attention)
        assertTrue(later.longestGlance30S >= 2.4)
    }

    @Test
    fun mirrorCheckIsOnlyAGlance() {
        val m = DriverMonitor()
        run(m, 0, 30_000, f = ::normal)
        val s = run(m, 30_100, 30_800) { t -> FaceSample(t, true, roadYaw + 35, roadPitch, 10.0, 0.0, 0.05, 80.0) }
        assertEquals(Attention.GLANCING, s.attention)
        val back = run(m, 30_900, 32_000, f = ::normal)
        assertEquals(Attention.ATTENTIVE, back.attention)
    }

    @Test
    fun microsleepIsDrowsy() {
        val events = mutableListOf<String>()
        val m = DriverMonitor { events += it }
        run(m, 0, 30_000, f = ::normal)
        run(m, 30_100, 31_600) { t -> road(t, 0.9) }
        val s = run(m, 31_700, 32_600, f = ::normal)
        assertEquals(Attention.DROWSY, s.attention)
        assertEquals(1, s.microsleeps5Min)
        assertTrue(events.any { it.startsWith("eyes closed") })
    }

    @Test
    fun everyMicrosleepIsReportedAndLongOnesKeepAlarming() {
        val events = mutableListOf<ManeuverEvent>()
        val still = mutableListOf<Double>()
        val m = DriverMonitor().apply { onDriverEvent = { events += it }; onStillClosed = { still += it } }
        run(m, 0, 30_000, f = ::normal)
        run(m, 30_100, 32_000) { t -> road(t, 0.9) }      // 2 s
        run(m, 32_100, 35_000, f = ::normal)
        run(m, 35_100, 47_000) { t -> road(t, 0.9) }      // 12 s, 3 s after the first
        run(m, 47_100, 48_000, f = ::normal)
        assertEquals(2, events.count { it.type == ManeuverType.DROWSY })
        assertTrue(still.size >= 3, "still-closed alarms ${still}")
    }

    @Test
    fun repeatedMicrosleepsRaiseSleepinessAtOnce() {
        val m = DriverMonitor()
        var st = run(m, 0, 60_000, f = ::normal)
        assertTrue((st.kss ?: 0.0) < 4.0)
        for (k in 0 until 2) {
            val from = 60_000L + k * 20_000
            run(m, from + 100, from + 2_500) { t -> road(t, 0.9) }   // 2.4 s
            st = run(m, from + 2_600, from + 20_000, f = ::normal)
        }
        assertTrue((st.kss ?: 0.0) > 8.0, "kss ${st.kss}")
        assertEquals(Attention.DROWSY, st.attention)
        // Alert again: back under Tired within about 4 minutes.
        val later = run(m, 100_100, 340_000, f = ::normal)
        assertTrue((later.kss ?: 10.0) < 6.0, "kss after 4 min ${later.kss}")
    }

    @Test
    fun noDriverEventsWhenParkingSlowly() {
        val events = mutableListOf<ManeuverEvent>()
        val m = DriverMonitor().apply { onDriverEvent = { events += it } }
        run(m, 0, 30_000, f = ::normal)
        run(m, 30_100, 36_000) { t -> FaceSample(t, true, roadYaw - 40, roadPitch, 0.0, 0.0, 0.05, 12.0) }   // looking around at 12 km/h
        run(m, 36_100, 38_000) { t -> road(t, 0.9).copy(speedKmh = 12.0) }
        assertTrue(events.isEmpty(), "$events")
    }

    @Test
    fun microsleepLengthIsASetting() {
        val m = DriverMonitor().apply { microsleepMs = 3_000 }
        run(m, 0, 30_000, f = ::normal)
        run(m, 30_100, 32_100) { t -> road(t, 0.9) }   // 2 s: not a microsleep at a 3 s setting
        assertEquals(0, run(m, 32_200, 33_000, f = ::normal).microsleeps5Min)
        run(m, 33_100, 36_600) { t -> road(t, 0.9) }   // 3.5 s
        assertEquals(1, run(m, 36_700, 37_500, f = ::normal).microsleeps5Min)
    }

    @Test
    fun riskyEventGetsTheDriverFactor() {
        val m = DriverMonitor()
        run(m, 0, 30_000, f = ::normal)
        // Looking at the phone for 2 s, then a hard brake.
        run(m, 30_100, 32_000) { t -> FaceSample(t, true, roadYaw - 40, roadPitch, 0.0, 0.0, 0.05, 80.0) }
        run(m, 32_100, 32_500, f = ::normal)
        val brake = ManeuverEvent(ManeuverType.NEAR_MISS, 0, 32_300, 33_000, 80.0, 0.0, 0.0, 0.0, 0.0, 0.0, false, false)
        assertEquals("distracted", m.annotate(brake).driverFactor)
        // The driver events themselves get no factor.
        assertNull(m.annotate(brake.copy(type = ManeuverType.DISTRACTED)).driverFactor)
    }

    @Test
    fun wobblyScoreDuringLongClosureIsOneMicrosleep() {
        val m = DriverMonitor()
        run(m, 0, 30_000, f = ::normal)
        // 3 s with eyes shut, but every 7th frame the score dips to "open" and some frames sit just under the level.
        val s = run(m, 30_100, 33_000) { t -> val k = (t / 100) % 7; road(t, when (k) { 0L -> 0.1; 3L -> 0.70; else -> 0.9 }) }
        assertEquals(Attention.DROWSY, s.attention)
        val after = run(m, 33_100, 34_000, f = ::normal)
        assertEquals(1, after.microsleeps5Min)
        // A 0.6 s closure is a long blink now, not a microsleep.
        val m2 = DriverMonitor()
        run(m2, 0, 30_000, f = ::normal)
        run(m2, 30_100, 30_600) { t -> road(t, 0.9) }
        assertEquals(0, run(m2, 30_700, 32_000, f = ::normal).microsleeps5Min)
    }

    @Test
    fun slowHeavyBlinksRaisePerclos() {
        val m = DriverMonitor()
        // 0.4 s closures every 3 s: ~13% of the time closed -> tired after some minutes, not drowsy.
        val early = run(m, 0, 70_000) { t -> road(t, if (t % 3000 < 400) 0.9 else 0.1) }
        val p = assertNotNull(early.perclos)
        assertTrue(p in 0.10..0.15, "perclos $p")
        assertEquals(Attention.ATTENTIVE, early.attention, "sleepiness builds slowly")
        val s = run(m, 70_100, 15 * 60_000L) { t -> road(t, if (t % 3000 < 400) 0.9 else 0.1) }
        assertEquals(Attention.TIRED, s.attention, "kss ${s.kss}")
    }

    @Test
    fun noFaceAfterTwoSeconds() {
        val m = DriverMonitor()
        run(m, 0, 20_000, f = ::normal)
        val s = run(m, 20_100, 23_000) { t -> FaceSample(t, false) }
        assertEquals(Attention.NO_FACE, s.attention)
        assertNull(s.onRoad)
    }

    @Test
    fun annotateEventWithLookBeforeIt() {
        val m = DriverMonitor()
        run(m, 0, 30_000, f = ::normal)
        // Looking away from 30.0 to 31.8 s, then hard brake at 32.0 s.
        run(m, 30_100, 31_800) { t -> FaceSample(t, true, roadYaw - 40, roadPitch, 0.0, 0.0, 0.05, 80.0) }
        run(m, 31_900, 36_000, f = ::normal)
        val e = ManeuverEvent(ManeuverType.NEAR_MISS, 0, 32_000, 33_500, 70.0, 0.0, 0.0, 0.0, 0.0, 0.0, false, false)
        val a = m.annotate(e)
        assertEquals("looking away", a.driverLook)
        assertTrue((a.driverGlanceS ?: 0.0) >= 1.6, "${a.driverGlanceS}")
        // Earlier event with eyes on road.
        val calm = m.annotate(e.copy(startMs = 29_000, endMs = 29_500))
        assertEquals("eyes on road", calm.driverLook)
        // Before the camera ran: unchanged.
        assertNull(DriverMonitor().annotate(e).driverLook)
    }

    @Test
    fun eyesThatLookHalfShutStillCountAsOpen() {
        val m = DriverMonitor()
        // This driver's open eyes score 0.6 (camera below eye level); real blinks reach 0.95.
        val s = run(m, 0, 70_000) { t -> road(t, if (t % 4000 < 150) 0.95 else 0.6) }
        assertEquals(Attention.ATTENTIVE, s.attention)
        assertTrue(!s.eyesClosed)
        assertTrue(s.closedLevel in 0.75..0.85, "level ${s.closedLevel}")
        assertTrue((s.perclos ?: 1.0) < 0.06)
    }

    @Test
    fun drowsyAfterMicrosleepClearsAfterThirtySeconds() {
        val m = DriverMonitor()
        run(m, 0, 30_000, f = ::normal)
        run(m, 30_100, 31_600) { t -> road(t, 0.9) }
        val soon = run(m, 31_700, 45_000, f = ::normal)
        assertEquals(Attention.DROWSY, soon.attention)
        assertTrue(soon.reason!!.startsWith("microsleep"), soon.reason)
        val later = run(m, 45_100, 63_000, f = ::normal)
        // No longer Drowsy, but one microsleep keeps the sleepiness level up: Tired.
        assertEquals(Attention.TIRED, later.attention)
        assertEquals(1, later.microsleeps5Min)
    }

    @Test
    fun lookAwayLimitDependsOnSpeed() {
        assertEquals(4.0, DriverMonitor.glanceLimitS(30.0))
        assertEquals(4.0, DriverMonitor.glanceLimitS(50.0), 0.05)
        assertEquals(2.0, DriverMonitor.glanceLimitS(100.0), 0.05)
        assertEquals(2.0, DriverMonitor.glanceLimitS(130.0))
        // In town (40 km/h) a 3 s look at the console is not yet distraction.
        val m = DriverMonitor()
        run(m, 0, 30_000) { t -> normal(t).copy(speedKmh = 40.0) }
        val s = run(m, 30_100, 33_100) { t -> FaceSample(t, true, roadYaw - 30, roadPitch - 10, 0.0, 0.0, 0.05, 40.0) }
        assertEquals(Attention.GLANCING, s.attention)
        val s2 = run(m, 33_200, 34_500) { t -> FaceSample(t, true, roadYaw - 30, roadPitch - 10, 0.0, 0.0, 0.05, 40.0) }
        assertEquals(Attention.DISTRACTED, s2.attention)
    }

    @Test
    fun threeYawnsAreTiredAndYawnSquintIsNotEyesClosed() {
        val events = mutableListOf<String>()
        val m = DriverMonitor { events += it }
        var s = run(m, 0, 30_000, f = ::normal)
        // 3 yawns a minute apart, then several quiet minutes: the level has time to climb.
        for (k in 0 until 3) {
            val from = 30_000L + k * 60_000
            // 3 s yawn with eyes squeezed, then normal driving.
            run(m, from + 100, from + 3_000) { t -> road(t, 0.9).copy(mouthOpen = 0.8) }
            s = run(m, from + 3_100, from + 60_000, f = ::normal)
        }
        assertEquals(3, events.count { it == "yawn" })
        s = run(m, 210_100, 480_000, f = ::normal)
        assertEquals(3, s.yawns15Min)
        assertTrue((s.kss ?: 0.0) > 4.5, "yawns raise KSS ${s.kss}")
        assertEquals(0, s.microsleeps5Min)
        // Talking: mouth opens briefly, no yawn.
        val m2 = DriverMonitor()
        val s2 = run(m2, 0, 60_000) { t -> normal(t).copy(mouthOpen = if (t % 1000 < 400) 0.6 else 0.1) }
        assertEquals(0, s2.yawns15Min)
    }

    @Test
    fun karolinskaEstimateRisesWithSleepiness() {
        val alert = run(DriverMonitor(), 0, 70_000, f = ::normal)
        val a = assertNotNull(alert.kss)
        assertTrue(a in 2.5..4.0, "alert KSS $a")
        // Heavy eyes: 1.2 s closures every 4 s (microsleeps) plus long blinks: falling asleep.
        val m = DriverMonitor()
        val sleepyEyes: (Long) -> FaceSample = { t -> road(t, if (t % 4000 < 1200 || t % 4000 in 2400..2750) 0.9 else 0.1) }
        // Even with these strong signs from the start, the level climbs over many minutes.
        val five = assertNotNull(run(m, 0, 5 * 60_000L, f = sleepyEyes).kss)
        assertTrue(five in 4.0..6.0, "KSS after 5 min $five")
        val ten = assertNotNull(run(m, 5 * 60_000L + 100, 10 * 60_000L, f = sleepyEyes).kss)
        assertTrue(ten < 8.0, "KSS after 10 min $ten")
        val sleepy = run(m, 10 * 60_000L + 100, 17 * 60_000L, f = sleepyEyes)
        val k = assertNotNull(sleepy.kss)
        assertTrue(k > 8.0 && k < 10.0, "sleepy KSS after 17 min $k")
        assertEquals(Attention.DROWSY, sleepy.attention)
    }

    @Test
    fun distractionAndMicrosleepBecomeEvents() {
        val events = mutableListOf<ManeuverEvent>()
        val m = DriverMonitor().apply { onDriverEvent = { events += it } }
        run(m, 0, 30_000, f = ::normal)
        // 4 s look away at 80 km/h (limit ~2.5 s): one event, while still looking away.
        run(m, 30_100, 34_100) { t -> FaceSample(t, true, roadYaw - 40, roadPitch, 0.0, 0.0, 0.05, 80.0) }
        assertEquals(listOf(ManeuverType.DISTRACTED), events.map { it.type })
        assertTrue((events[0].driverGlanceS ?: 0.0) in 2.3..2.8, "${events[0].driverGlanceS}")
        run(m, 34_200, 40_000, f = ::normal)
        run(m, 40_100, 41_600) { t -> road(t, 0.9) }
        run(m, 41_700, 45_000, f = ::normal)
        assertEquals(listOf(ManeuverType.DISTRACTED, ManeuverType.DROWSY), events.map { it.type })
    }
}
