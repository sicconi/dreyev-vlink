package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TpmsSensorsTest {
    private val base = mapOf(Corner.FL to 1L, Corner.FR to 2L, Corner.RL to 3L, Corner.RR to 4L)

    @Test fun unchanged() = assertTrue(TpmsSensors.compare(base, base).isEmpty())

    @Test fun swapAndNewSensor() {
        val now = mapOf(Corner.FL to 4L, Corner.FR to 2L, Corner.RL to 9L, Corner.RR to 1L)
        val ch = TpmsSensors.compare(base, now)
        assertEquals("FL and RR swapped; new sensor at RL", TpmsSensors.describe(ch))
    }

    @Test fun rotation() {
        // Front to back on the same side, back to the front crossing over.
        val now = mapOf(Corner.FL to 4L, Corner.FR to 3L, Corner.RL to 1L, Corner.RR to 2L)
        assertEquals("RR sensor moved to FL; RL sensor moved to FR; FL sensor moved to RL; FR sensor moved to RR",
            TpmsSensors.describe(TpmsSensors.compare(base, now)))
    }

    @Test fun hexAndProfile() {
        assertEquals("1A2B3C4D", TpmsSensors.hex(0x1A2B3C4DL))
        val profile = ManufacturerProfile.fromJson(java.io.File("../app/src/main/assets/profiles/hyundai-ioniq5.json").readText())
        val p = profile.pids.first { it.signal == MfrSignal.TPMS_ID_RR }
        val bytes = IntArray(24); bytes[16] = 0xFE; bytes[17] = 0xDC; bytes[18] = 0xBA; bytes[19] = 0x98
        assertEquals(0xFEDCBA98L, p.toMetric(p.formula.eval(bytes)).toLong())
    }
}
