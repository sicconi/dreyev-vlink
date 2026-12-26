package com.dreyev.vlink.obd

import com.dreyev.vlink.obd.TripTracker.End
import com.dreyev.vlink.obd.TripTracker.Phase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TripTrackerTest {
    private val t = TripTracker()
    private var now = 1_000_000L

    /** Runs [seconds], one update a second; returns the end reason (and second) if the trip ended. */
    private fun run(seconds: Int, engine: EngineState? = null, car: Double? = null, gps: Double? = null, kw: Double? = null, src: Source = Source.MFR): Pair<End, Int>? {
        for (i in 1..seconds) {
            now += 1_000
            val s = VehicleState(
                engine = engine?.let { Reading(it, src, "", now) }, speedKmh = car?.let { Reading(it, Source.OBD, "", now) },
                gps = gps?.let { Reading(GpsFix(0.0, 0.0, null, it, null, null, null), Source.PHONE, "", now) },
                hvPowerKw = kw?.let { Reading(it, Source.MFR, "", now) },
            )
            t.update(s, now)?.let { return it to i }
        }
        return null
    }
    private fun drive() { assertNull(run(300, EngineState.ON, 50.0, 50.0)); assertEquals(Phase.DRIVING, t.phase) }

    @Test fun switchedOffEndsInSeconds() {
        drive()
        val (end, s) = run(60, EngineState.OFF, 0.0, 0.0)!!
        assertEquals(End.CAR_OFF, end); assertEquals(6, s); assertEquals(Phase.IDLE, t.phase)
        assertNull(run(600, EngineState.OFF, 0.0, 25.0))   // GPS jumps in a garage: no new trip
        assertEquals(Phase.IDLE, t.phase)
    }

    @Test fun longStopWithCarOnIsStillATrip() {
        drive(); assertNull(run(1_800, EngineState.ON, 0.0, 0.0, kw = 1.0)); assertEquals(Phase.DRIVING, t.phase)
    }

    @Test fun adapterGoesSilent() {
        drive()
        assertNull(run(60)); assertEquals(Phase.PAUSED, t.phase)
        assertEquals(End.SILENT, run(60)!!.first)
    }

    @Test fun droppedLinkWhileDrivingOrAtALight() {
        drive()
        assertNull(run(300, gps = 80.0)); assertEquals(Phase.DRIVING, t.phase)
        assertNull(run(50, gps = 0.0)); assertNull(run(5, EngineState.ON, 0.0)); assertEquals(Phase.DRIVING, t.phase)
    }

    @Test fun gasStartStop() {
        assertNull(run(60, EngineState.ON, 50.0, src = Source.OBD))
        assertNull(run(120, EngineState.OFF, 0.0, src = Source.OBD))   // two-minute light
        assertNull(run(10, EngineState.ON, 20.0, src = Source.OBD)); assertEquals(Phase.DRIVING, t.phase)
        assertEquals(End.ENGINE_OFF, run(300, EngineState.OFF, 0.0, src = Source.OBD)!!.first)
    }

    @Test fun hybridCoastingEngineOff() { assertNull(run(600, EngineState.OFF, 60.0, src = Source.OBD)); assertEquals(Phase.DRIVING, t.phase) }

    @Test fun chargingWithReadyStuckOn() {
        drive()
        assertEquals(End.CHARGING, run(120, EngineState.ON, 0.0, kw = -90.0)!!.first)
        assertNull(run(600, EngineState.ON, 0.0, kw = 0.0)); assertEquals(Phase.IDLE, t.phase)   // charge done, nobody drives
        assertNull(run(5, EngineState.ON, 30.0, kw = 10.0)); assertEquals(Phase.DRIVING, t.phase)
    }

    @Test fun gpsOnly() {
        assertNull(run(3, gps = 40.0)); assertEquals(Phase.IDLE, t.phase)
        assertNull(run(60, gps = 40.0)); assertEquals(Phase.DRIVING, t.phase)
        assertNull(run(120, gps = 0.0)); assertEquals(Phase.PAUSED, t.phase)       // long light
        assertNull(run(20, gps = 40.0)); assertEquals(Phase.DRIVING, t.phase)
        assertEquals(End.STILL, run(400, gps = 3.0)!!.first)                       // walking away
    }

    @Test fun leftTheVehicle() {
        assertNull(run(60, gps = 40.0)); assertNull(run(20, gps = 2.0))
        t.leftVehicle(now)
        assertEquals(End.LEFT, run(60, gps = 4.0)!!.first)
        // Android's guess doesn't beat a car that says it is on.
        drive(); t.leftVehicle(now); assertNull(run(300, EngineState.ON, 0.0))
    }
}
