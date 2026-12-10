package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertTrue

class SceneDescriberTest {
    @Test fun describesScene() {
        val t = SceneDescriber.describe(listOf(
            SceneDescriber.Obj("truck", ObjectGroup.VEHICLE, 42f, null, 0.8f, false),
            SceneDescriber.Obj("car", ObjectGroup.VEHICLE, 18.4f, 3.2f, 0.5f, true),
            SceneDescriber.Obj("car", ObjectGroup.VEHICLE, 25f, null, 0.2f, false, 1.4f, "left"),
        ), 0.3f, true, 200, imperial = false, fps = 17f).joinToString("\n")
        println(t)
        assertTrue("Directly ahead in our path: car at 18 m, closing, time to collision 3.2 s" in t)
        assertTrue("car, left of our lane, 25 m, CUTTING IN from the left in 1.4 s" in t)
        assertTrue("0.3 m right of lane center" in t)
        assertTrue(SceneDescriber.describe(emptyList(), null, false, 9_000, true).single().startsWith("Camera: not running"))
    }
}
