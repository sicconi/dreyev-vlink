package com.dreyev.vlink.obd

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class TuneUpTest {
    @Test fun speedCheckKeepsRepliesCorrect() = runBlocking {
        val sim = SimulatedElm327(latencyMs = 1)
        val elm = Elm327(sim)
        elm.initialize()
        val before = elm.query("010D")
        val note = elm.tuneUp("7E0", "220101")
        assertTrue(note.contains("per request"), note)
        val after = elm.query("010D")
        assertTrue(before is ObdResult.Data && after is ObdResult.Data)
        assertFalse(note.isBlank())
    }

    @Test fun singleFrameDetection() {
        assertTrue(Elm327.isSingleFrame("410D3C\r\r"))
        assertFalse(Elm327.isSingleFrame("014\r0:490201314847\r1:434D3832363333"))
        assertFalse(Elm327.isSingleFrame("410D3C\r410D3D"))
    }
}
