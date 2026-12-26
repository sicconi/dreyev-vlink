package com.dreyev.vlink.obd

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

class EfficiencyTest {
    @Test fun steadyCruiseGivesSameInstantAndTrip() {
        val tr = EfficiencyTracker()
        var e: Efficiency? = null
        // 100 km/h at 16 kW for 20 s → 6.25 km/kWh (3.9 mi/kWh, 16 kWh/100 km).
        for (i in 0..80) e = tr.add(1_000L + i * 250, 100.0, 16.0, electric = true, estimated = false)
        assertEquals(6.25, e!!.instant!!, 0.01)
        assertEquals(6.25, e.trip!!, 0.01)
        assertEquals(3.88, UnitPrefs().efficiency(6.25, true), 0.01)
        assertEquals(16.0, UnitPrefs(system = UnitSystem.METRIC).efficiency(6.25, true), 0.01)
    }

    @Test fun regenIsFlaggedAndCountsBack() {
        val tr = EfficiencyTracker()
        for (i in 0..80) tr.add(1_000L + i * 250, 100.0, 16.0, true, false)
        var e: Efficiency? = null
        for (i in 81..100) e = tr.add(1_000L + i * 250, 80.0, -20.0, true, false)
        assertTrue(e!!.recovering)
        assertNull(e.instant)
        assertTrue(e.trip!! > 6.25)
    }

    @Test fun resetsKeepLongTermUntilAskedAndGapsAreIgnored() {
        val tr = EfficiencyTracker(EfficiencyTotals(100.0, 20.0))
        for (i in 0..40) tr.add(1_000L + i * 250, 90.0, 6.0, false, true)
        tr.add(1_000L + 60_000, 90.0, 6.0, false, true) // 50 s gap: not integrated
        val before = tr.lifetimeTotals
        assertEquals(100.25, before.km, 0.01)
        tr.resetTrip()
        assertEquals(before.km, tr.lifetimeTotals.km, 1e-9)
        tr.resetLifetime()
        assertEquals(0.0, tr.lifetimeTotals.km, 1e-9)
        assertEquals(30.0, EfficiencyTracker.fuelLphFromMaf(30.0 * 14.7 * 745 / 3600), 1e-6)
    }

    @Test fun chargingAtStandstillIsNotRegen() {
        val tr = EfficiencyTracker()
        var t = 1_000L
        // 10 minutes driving at 60 km/h using 15 kW: 10 km on 2.5 kWh = 4 km/kWh.
        repeat(2400) { tr.add(t, 60.0, 15.0, true, false); t += 250 }
        // Then 30 minutes on a 150 kW charger, parked.
        var e = tr.add(t, 0.0, -150.0, true, false)
        repeat(7200) { t += 250; e = tr.add(t, 0.0, -150.0, true, false) }
        val trip = e.trip
        kotlin.test.assertNotNull(trip)
        kotlin.test.assertEquals(4.0, trip, 0.05)
    }
}
