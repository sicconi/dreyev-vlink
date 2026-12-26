package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VehicleSnapshotTest {
    @Test fun describesValuesWithUnitsSourcesAndAge() {
        val now = 100_000L
        val s = VehicleState(
            speedKmh = Reading(100.0, Source.OBD, "0D", now),
            socPct = Reading(81.24, Source.MFR, timeMs = now - 30_000),
        )
        val us = VehicleSnapshot.describe(s, UnitPrefs(), now, extra = listOf("Page: Drive"))
        assertTrue("Speed: 62 mph (OBD 0D)" in us, us)
        assertTrue("HV battery charge (SoC): 81.2 % (MFR) [30 s old]" in us, us)
        assertTrue("Page: Drive" in us)
        assertFalse("Engine RPM" in us) // missing values are left out
        val metric = VehicleSnapshot.describe(s, UnitPrefs(UnitSystem.METRIC, TempUnit.C), now)
        assertTrue("Speed: 100 km/h" in metric, metric)
    }
}
