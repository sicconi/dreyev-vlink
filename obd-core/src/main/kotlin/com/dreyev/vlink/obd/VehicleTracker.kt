package com.dreyev.vlink.obd

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** One detector box in image pixels (upright image), with the model's class name and score. */
data class VisionBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val label: String, val score: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

/** What kind of object a detector class is: decides how distance is measured and whether TTC applies. */
enum class ObjectGroup { VEHICLE, PERSON, ANIMAL, SIGN }

/** Typical real size in meters, and the group. [byHeight]: measure distance by the height only. */
data class ObjectKind(val widthM: Float, val heightM: Float, val group: ObjectGroup, val byHeight: Boolean = false)

/** A followed object: the latest box, its estimated distance and time to collision. */
data class TrackedVehicle(
    val id: Int,
    /** The latest box; its label is the one this object was most confidently recognized as. */
    val box: VisionBox,
    /** Meters, from the box size and the object type's typical size. Rough: about ±20 %. */
    val distanceM: Float?,
    /** Seconds until the gap closes at the current closing rate; null when not closing (or a sign). */
    val ttcS: Float?,
    /** Frames this object has been seen; boxes seen once are not drawn. */
    val hits: Int,
) {
    val group: ObjectGroup? get() = VehicleTracker.KINDS[box.label]?.group
}

/**
 * Follows the detector's boxes from frame to frame and estimates, for each object:
 *  - its label: the class with the highest total score so far, so a motorcycle recognized up
 *    close stays a motorcycle when the detector calls it a car for a frame.
 *  - distance = focal length (px) × typical real size / box size (px). Height is used when the
 *    vehicle is seen at an angle (its box is then much wider than a rear view), and always for
 *    people, animals and signs; width otherwise, and when the box is cut by the bottom edge.
 *  - time to collision from how fast the box grows: TTC = 1 / d(ln size)/dt, fitted over the
 *    last [WINDOW_MS]. This needs no distance and no speed, so it works for any closing speed.
 */
class VehicleTracker(private val window: Long = WINDOW_MS) {
    private class Track(val id: Int, var box: VisionBox, var lastMs: Long) {
        val sizes = ArrayDeque<Pair<Long, Float>>()
        val votes = HashMap<String, Float>()
        var dist: Float? = null
        var hits = 1
        fun vote(b: VisionBox) { votes[b.label] = (votes[b.label] ?: 0f) + b.score }
        val label get() = votes.maxByOrNull { it.value }?.key ?: box.label
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 1

    /**
     * Feed one frame's boxes. [focalPx] is the camera's focal length in pixels of this image,
     * [imageH] its height. Returns the objects currently tracked.
     */
    fun update(boxes: List<VisionBox>, tMs: Long, focalPx: Float, imageH: Float): List<TrackedVehicle> {
        // Greedy match by overlap, best pairs first. A rider and the bike overlap almost fully, so
        // the same group wins a near tie: the person stays a person and the bike a bike.
        val pairs = ArrayList<Triple<Float, Track, VisionBox>>()
        for (t in tracks) for (b in boxes) {
            val o = iou(t.box, b)
            if (o < MIN_IOU) continue
            val same = KINDS[t.label]?.group == KINDS[b.label]?.group
            pairs += Triple(o + if (same) 0.25f else 0f, t, b)
        }
        pairs.sortByDescending { it.first }
        val usedT = HashSet<Track>(); val usedB = HashSet<VisionBox>()
        for ((_, t, b) in pairs) {
            if (t in usedT || b in usedB) continue
            usedT += t; usedB += b
            t.box = b; t.lastMs = tMs; t.hits++; t.vote(b)
        }
        for (b in boxes) if (b !in usedB) { val t = Track(nextId++, b, tMs).also { it.vote(b) }; tracks += t; usedT += t }
        tracks.removeAll { tMs - it.lastMs > LOST_MS }

        return tracks.filter { it.lastMs == tMs }.map { t ->
            val b = t.box.copy(label = t.label)
            // Box size used for growth: the height is steady when a car turns, the width is not.
            t.sizes.addLast(tMs to b.height)
            while (t.sizes.size > 2 && tMs - t.sizes.first().first > window) t.sizes.removeFirst()
            val raw = distance(b, focalPx, imageH)
            t.dist = if (raw == null) null else t.dist?.let { it + (raw - it) * 0.3f } ?: raw
            val ttc = if (KINDS[b.label]?.group == ObjectGroup.SIGN) null else ttc(t.sizes, b.bottom >= imageH - 2f)
            TrackedVehicle(t.id, b, t.dist, ttc, t.hits)
        }
    }

    fun clear() { tracks.clear() }

    private fun ttc(s: ArrayDeque<Pair<Long, Float>>, cut: Boolean): Float? {
        if (cut || s.size < 4 || s.last().first - s.first().first < window / 2) return null
        // Least squares slope of ln(size) against time (seconds).
        val t0 = s.first().first
        var n = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for ((t, v) in s) {
            if (v <= 1f) continue
            val x = (t - t0) / 1000.0; val y = ln(v.toDouble())
            n++; sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val d = n * sxx - sx * sx
        if (n < 4 || d <= 0) return null
        val k = (n * sxy - sx * sy) / d          // 1/s: relative growth rate
        if (k <= MIN_GROWTH) return null
        return (1.0 / k).toFloat().takeIf { it <= MAX_TTC_S }
    }

    companion object {
        const val WINDOW_MS = 1_000L
        const val LOST_MS = 600L
        const val MIN_IOU = 0.3f
        /** Growth below 2 %/s is noise (or a TTC over 50 s): no TTC. */
        const val MIN_GROWTH = 0.02
        const val MAX_TTC_S = 20f

        /** Detector (COCO) classes we show, with typical width and height in meters. */
        val KINDS: Map<String, ObjectKind> = mapOf(
            "car" to ObjectKind(1.85f, 1.55f, ObjectGroup.VEHICLE),
            "truck" to ObjectKind(2.5f, 3.4f, ObjectGroup.VEHICLE),
            "bus" to ObjectKind(2.55f, 3.2f, ObjectGroup.VEHICLE),
            "motorcycle" to ObjectKind(0.8f, 1.4f, ObjectGroup.VEHICLE),
            "bicycle" to ObjectKind(0.6f, 1.7f, ObjectGroup.VEHICLE),
            "person" to ObjectKind(0.5f, 1.7f, ObjectGroup.PERSON, byHeight = true),
            "dog" to ObjectKind(0.8f, 0.6f, ObjectGroup.ANIMAL, byHeight = true),
            "cat" to ObjectKind(0.45f, 0.3f, ObjectGroup.ANIMAL, byHeight = true),
            "horse" to ObjectKind(2.2f, 1.6f, ObjectGroup.ANIMAL, byHeight = true),
            "cow" to ObjectKind(2.2f, 1.4f, ObjectGroup.ANIMAL, byHeight = true),
            "sheep" to ObjectKind(1.2f, 0.8f, ObjectGroup.ANIMAL, byHeight = true),
            "bear" to ObjectKind(1.6f, 1.0f, ObjectGroup.ANIMAL, byHeight = true),
            "bird" to ObjectKind(0.3f, 0.25f, ObjectGroup.ANIMAL, byHeight = true),
            // The housing of a 3-light signal, and a US stop sign (30 in).
            "traffic light" to ObjectKind(0.35f, 1.0f, ObjectGroup.SIGN, byHeight = true),
            "stop sign" to ObjectKind(0.76f, 0.76f, ObjectGroup.SIGN),
        )

        fun distance(b: VisionBox, focalPx: Float, imageH: Float): Float? {
            val k = KINDS[b.label] ?: return null
            if (focalPx <= 0f || b.width <= 1f || b.height <= 1f) return null
            val cut = b.bottom >= imageH - 2f
            // A rear view is about as wide as tall times w/h; a much wider box shows the side too.
            val angled = b.width / b.height > (k.widthM / k.heightM) * 1.35f
            val d = if ((k.byHeight || angled) && !cut) focalPx * k.heightM / b.height else focalPx * k.widthM / b.width
            return d.coerceIn(0.5f, 300f)
        }

        fun iou(a: VisionBox, b: VisionBox): Float {
            val iw = min(a.right, b.right) - max(a.left, b.left)
            val ih = min(a.bottom, b.bottom) - max(a.top, b.top)
            if (iw <= 0f || ih <= 0f) return 0f
            val i = iw * ih
            return i / (a.width * a.height + b.width * b.height - i)
        }
    }
}
