package com.dreyev.vlink.obd

import java.util.Locale
import kotlin.math.roundToInt

/**
 * The Camera page's view of the road as text for the assistant: each tracked object with its type,
 * rough distance, time to collision, where it is (our lane / left / right) and cut-ins.
 */
object SceneDescriber {
    data class Obj(
        val label: String, val group: ObjectGroup?, val distanceM: Float?, val ttcS: Float?,
        /** Box center across the image, 0 = left edge, 1 = right edge. */
        val xFrac: Float,
        /** In our lane; null when the lane lines aren't known. */
        val inLane: Boolean?,
        /** Moving into our lane: seconds until it reaches our lane line, and from which side. */
        val cutInS: Float? = null, val cutInSide: String? = null,
    )

    fun describe(objs: List<Obj>, laneOffsetM: Float?, lanesKnown: Boolean, ageMs: Long, imperial: Boolean, fps: Float? = null): List<String> {
        val out = ArrayList<String>()
        if (ageMs > 3_000) {
            out += "Camera: not running now (the road camera runs while the Camera page is open, and during trips when the Road camera setting is on). Last view ${ageMs / 1000} s ago, not current."
            return out
        }
        out += "Camera (phone camera facing the road, live" + (fps?.let { ", %.0f fps".format(Locale.US, it) } ?: "") + "; distances are rough estimates from box size, about ±20 %):"
        out += "  Our lane: " + when {
            !lanesKnown -> "lane lines not detected"
            laneOffsetM == null -> "detected"
            else -> "car is %s %s of lane center".format(Locale.US, dist(kotlin.math.abs(laneOffsetM), imperial), if (laneOffsetM >= 0) "right" else "left")
        }
        if (objs.isEmpty()) { out += "  Objects: none detected"; return out }
        val sorted = objs.sortedBy { it.distanceM ?: Float.MAX_VALUE }.take(12)
        val ahead = sorted.firstOrNull { it.inLane == true && it.group != ObjectGroup.SIGN }
            ?: if (!lanesKnown) sorted.firstOrNull { it.xFrac in 0.33f..0.67f && it.group != ObjectGroup.SIGN } else null
        ahead?.let { out += "  Directly ahead in our path: ${it.label}" + (it.distanceM?.let { d -> " at ${dist(d, imperial)}" } ?: "") + (it.ttcS?.let { t -> ", closing, time to collision %.1f s".format(Locale.US, t) } ?: ", not closing") }
        out += "  Objects (${objs.size}, nearest first):"
        for (o in sorted) {
            val where = when (o.inLane) {
                true -> "in our lane"
                false -> if (o.xFrac < 0.5f) "left of our lane" else "right of our lane"
                null -> when { o.xFrac < 0.33f -> "left"; o.xFrac > 0.67f -> "right"; else -> "center" }
            }
            out += "  - ${o.label}, $where" +
                (o.distanceM?.let { ", ${dist(it, imperial)}" } ?: "") +
                (o.ttcS?.let { ", closing, TTC %.1f s".format(Locale.US, it) } ?: "") +
                (o.cutInS?.let { ", CUTTING IN from the ${o.cutInSide} in %.1f s".format(Locale.US, it) } ?: "")
        }
        return out
    }

    private fun dist(m: Float, imperial: Boolean) =
        if (imperial) "${(m * 3.281f).roundToInt()} ft (${m.roundToInt()} m)" else if (m < 10) "%.1f m".format(Locale.US, m) else "${m.roundToInt()} m"
}
