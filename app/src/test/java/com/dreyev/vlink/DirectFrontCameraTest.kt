package com.dreyev.vlink

import com.dreyev.vlink.data.DirectFrontCamera
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

/** The frame math of the front camera fallback; opening cameras needs a phone. */
class DirectFrontCameraTest {
    private fun buf(vararg v: Int) = ByteBuffer.wrap(ByteArray(v.size) { v[it].toByte() })

    @Test fun `upright turn for a usual front sensor`() {
        assertEquals(270, DirectFrontCamera.frontRotation(270, 0))  // portrait
        assertEquals(0, DirectFrontCamera.frontRotation(270, 1))    // landscape
        assertEquals(180, DirectFrontCamera.frontRotation(270, 3))  // the other landscape
    }

    @Test fun `padded rows and interleaved chroma`() {
        // 4x2: left half red, right half gray; 2 bytes of row padding, chroma step 2.
        val y = buf(76, 76, 128, 128, 9, 9, 76, 76, 128, 128)
        val u = buf(85, 0, 128)
        val v = buf(255, 0, 128)
        val out = IntArray(8)
        DirectFrontCamera.yuvToArgb(y, 6, u, v, 4, 2, 4, 2, out)
        for (i in listOf(0, 1, 4, 5)) {
            assertTrue(((out[i] shr 16) and 0xFF) > 250); assertTrue(((out[i] shr 8) and 0xFF) < 5); assertTrue((out[i] and 0xFF) < 5)
        }
        for (i in listOf(2, 3, 6, 7)) for (s in listOf(0, 8, 16)) assertTrue(abs(((out[i] shr s) and 0xFF) - 128) <= 1)
    }
}
