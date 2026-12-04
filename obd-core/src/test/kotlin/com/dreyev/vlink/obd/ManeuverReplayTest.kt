package com.dreyev.vlink.obd

import java.io.File
import kotlin.test.Test

/**
 * Replays recorded drives (maneuver-*.csv from the app) through the detector.
 * Runs only when MANEUVER_CSV names one or more files (comma-separated); prints what it finds.
 */
class ManeuverReplayTest {
    @Test fun replay() {
        val paths = System.getenv("MANEUVER_CSV")?.split(",")?.filter { it.isNotBlank() } ?: return
        System.getenv("FIT_AFTER_BINS")?.toIntOrNull()?.let { LaneChangeFitter.AFTER_BINS = it }
        for (path in paths) {
            println("=== ${File(path).name}")
            val d = ManeuverDetector().apply { trace = { if (System.getenv("MANEUVER_TRACE") != null) println("  . $it") } }
            File(path).useLines { lines ->
                val it = lines.iterator()
                val head = it.next().split(",")
                fun col(n: String) = head.indexOf(n)
                val cT = col("time_ms"); val cS = col("speed_kmh"); val cY = col("yaw_dps"); val cL = col("lat_g")
                val cSt = col("steer_deg"); val cAge = col("steer_age_ms"); val cTl = col("turn_l"); val cTr = col("turn_r")
                val cH = col("gps_heading"); val cRot = col("phone_rot_dps"); val cMark = col("mark")
                while (it.hasNext()) {
                    val r = it.next().split(",")
                    if (r.size < head.size - 5) continue
                    val t = r[cT].toLong()
                    val age = r[cAge].toLongOrNull()
                    if (r[cMark] == "1") println("  MARK at $t")
                    d.add(
                        ManeuverSample(
                            t, r[cY].toDouble(), r[cL].toDouble(), r[cS].toDoubleOrNull(), r[cSt].toDoubleOrNull(),
                            age?.let { a -> t - a }, r[cTl] == "1", r[cTr] == "1", r[cH].toDoubleOrNull(),
                            (r[cRot].toDoubleOrNull() ?: 0.0) > 25.0,
                        ),
                    )
                }
            }
            d.finish()
            for (e in d.events) println(
                "  %d %-24s %-5s %.1f s %3.0f km/h dy %.2f peak %.2f ψ %.1f° %.3f g jerk %.2f sig=%s creep %.2f t %.1f".format(
                    e.startMs, e.type, e.sideName, e.durationS, e.speedKmh, e.netOffsetM, e.peakOffsetM, e.peakHeadingDeg, e.peakLatG, e.peakJerkGps, e.signaled, e.creepM, e.fitT,
                ),
            )
        }
    }
}
