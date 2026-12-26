package com.dreyev.vlink.obd

import java.io.File
import kotlin.test.Test

/** Replays drive logs: NEARMISS_CSV=a.csv,b.csv ./gradlew -PcoreOnly=true :obd-core:test --tests '*NearMissReplayTest*' */
class NearMissReplayTest {
    @Test
    fun replay() {
        val paths = System.getenv("NEARMISS_CSV")?.split(",")?.filter { it.isNotBlank() } ?: return
        for (p in paths) {
            val lines = File(p).readLines()
            val h = lines.first().split(",").withIndex().associate { it.value to it.index }
            fun col(f: List<String>, n: String) = h[n]?.let { f.getOrNull(it) }?.takeIf { it.isNotBlank() }
            val out = ArrayList<ManeuverEvent>()
            val d = NearMissDetector { out += it }
            var lastFrame = -1L
            var view: RoadView? = null
            for (line in lines.drop(1)) {
                val f = line.split(",")
                val t = col(f, "time_ms")?.toLongOrNull() ?: continue
                val age = col(f, "cam_age_ms")?.toLongOrNull()
                if (age != null) {
                    val ft = t - age
                    if (ft != lastFrame) {
                        lastFrame = ft
                        view = RoadView(ft, col(f, "lane_off_m")?.toDoubleOrNull(), col(f, "lead"), col(f, "lead_m")?.toDoubleOrNull(), col(f, "lead_ttc_s")?.toDoubleOrNull())
                    }
                } else view = null
                d.add(NearMissSample(
                    t, col(f, "speed_kmh")?.toDoubleOrNull(), col(f, "long_g")?.toDoubleOrNull(), col(f, "yaw_dps")?.toDoubleOrNull() ?: 0.0,
                    col(f, "turn_l") == "1", col(f, "turn_r") == "1", (col(f, "phone_rot_dps")?.toDoubleOrNull() ?: 0.0) > 25.0, view,
                ))
            }
            d.finish()
            println("== $p: ${out.size} events")
            out.forEach { println("  ${it.type} ${it.startMs} ${"%.0f".format(it.speedKmh)} km/h ttc=${it.minTtcS} hw=${it.minHeadwayS} d=${it.minDistanceM} decel=${it.peakDecelG}") }
        }
    }
}
