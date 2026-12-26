package com.dreyev.vlink.obd

import org.json.JSONArray
import org.json.JSONObject

/** Which phone camera a watch task or a camera question uses. */
enum class WatchCamera { ROAD, CABIN }

/**
 * Something the driver asked to be told about ("tell me when you see a large blue building on the
 * right"). [local] is set when the phone's own detector knows the object (a truck, a person, a stop
 * sign, ...): then no picture leaves the phone. Otherwise frames go to Gemini.
 */
data class WatchTask(
    val id: Int,
    val what: String,
    /** Keep alerting ("every gas station") instead of stopping at the first match. */
    val every: Boolean,
    val camera: WatchCamera,
    val startMs: Long,
    val untilMs: Long,
    val local: LocalTarget? = null,
    val matches: Int = 0,
    val lastMatchMs: Long = 0,
)

/** A target the on-phone detector can find: COCO labels, and optionally a side of the picture. */
data class LocalTarget(val labels: Set<String>, val side: Int?) {
    /** True for an object of a wanted label whose box center (0..1 across the frame) is on the wanted side. */
    fun matches(label: String, centerX: Float): Boolean =
        label in labels && when (side) { 1 -> centerX < 0.45f; -1 -> centerX > 0.55f; else -> true }
}

/** One match. [box] is ymin, xmin, ymax, xmax in 0..1 of the frame, when known. */
data class WatchHit(val task: WatchTask, val where: String, val box: FloatArray?, val note: String)

/**
 * The driver's watch tasks (at most [MAX_TASKS], each ending after [DURATION_MS] or on "stop
 * watching"), the question Gemini gets for each frame, and how its answer is read. Pure logic:
 * the app does the camera, network and sound.
 */
class SceneWatch(private val clock: () -> Long = System::currentTimeMillis) {
    private val list = ArrayList<WatchTask>()
    private var nextId = 1

    val tasks: List<WatchTask> get() = synchronized(list) { list.toList() }

    sealed class Added {
        data class Ok(val task: WatchTask) : Added()
        data class Refused(val why: String) : Added()
    }

    fun add(what: String, every: Boolean, camera: WatchCamera): Added {
        val clean = what.trim().trimEnd('.', '!', '?')
        if (clean.isEmpty()) return Added.Refused("Say what to watch for.")
        val now = clock()
        synchronized(list) {
            expireLocked(now)
            if (list.size >= MAX_TASKS) return Added.Refused("Already watching for $MAX_TASKS things (${list.joinToString(", ") { it.what }}). Say stop watching first.")
            val t = WatchTask(nextId++, clean, every, camera, now, now + DURATION_MS, if (camera == WatchCamera.ROAD) localTarget(clean) else null)
            list += t
            return Added.Ok(t)
        }
    }

    /** Stops the tasks whose description contains [what] (all when null or blank); returns them. */
    fun stop(what: String? = null): List<WatchTask> = synchronized(list) {
        val q = what?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it !in setOf("all", "everything", "watching") }
        val gone = list.filter { q == null || it.what.lowercase().contains(q) || q.contains(it.what.lowercase()) }
        list.removeAll(gone.toSet())
        gone
    }

    /** Tasks past their time; removed. */
    fun expire(): List<WatchTask> = synchronized(list) { expireLocked(clock()) }

    private fun expireLocked(now: Long): List<WatchTask> {
        val gone = list.filter { now >= it.untilMs }
        list.removeAll(gone.toSet())
        return gone
    }

    /**
     * Records a match. A first-match task ends; an "every" task stays, and won't alert again for
     * [EVERY_GAP_MS] (the same building is seen in several frames). Returns false when the match
     * is ignored (task gone, or too soon after the last one).
     */
    fun matched(id: Int): Boolean = synchronized(list) {
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return false
        val t = list[i]
        val now = clock()
        if (t.matches > 0 && now - t.lastMatchMs < EVERY_GAP_MS) return false
        if (t.every) list[i] = t.copy(matches = t.matches + 1, lastMatchMs = now) else list.removeAt(i)
        true
    }

    /** Tasks that need Gemini on [camera]'s frames. */
    fun remote(camera: WatchCamera): List<WatchTask> = tasks.filter { it.local == null && it.camera == camera }

    fun local(): List<WatchTask> = tasks.filter { it.local != null }

    companion object {
        const val MAX_TASKS = 3
        const val DURATION_MS = 10 * 60_000L
        const val EVERY_GAP_MS = 20_000L
        /** One frame to Gemini this often while a task needs it. */
        const val INTERVAL_MS = 2_000L

        /**
         * Seconds between something coming into view and the spoken alert: on average half the
         * gap between frames, plus Gemini's answer time, plus starting to speak.
         */
        fun delayS(intervalMs: Long, answerMs: Long, local: Boolean): Double =
            if (local) 0.6 else (intervalMs / 2 + answerMs + 600) / 1000.0

        private val SIDES = listOf(
            Regex("""\b(?:on|to|at)\s+(?:the|my|our)\s+left(?:\s+side)?\b|\bleft[- ]hand side\b""") to 1,
            Regex("""\b(?:on|to|at)\s+(?:the|my|our)\s+right(?:\s+side)?\b|\bright[- ]hand side\b""") to -1,
        )
        private val AHEAD = Regex("""\b(?:ahead|in front|in front of us|in front of me|up ahead)\b""")
        private val ARTICLES = Regex("""^(?:a|an|the|any|some|another|one)\s+""")
        /** Spoken names -> detector labels. */
        private val NOUNS = mapOf(
            "car" to setOf("car"), "cars" to setOf("car"), "vehicle" to setOf("car", "truck", "bus", "motorcycle"), "vehicles" to setOf("car", "truck", "bus", "motorcycle"),
            "truck" to setOf("truck"), "trucks" to setOf("truck"), "lorry" to setOf("truck"), "pickup" to setOf("truck"),
            "bus" to setOf("bus"), "buses" to setOf("bus"), "motorcycle" to setOf("motorcycle"), "motorcycles" to setOf("motorcycle"),
            "motorbike" to setOf("motorcycle"), "motorbikes" to setOf("motorcycle"), "bicycle" to setOf("bicycle"), "bicycles" to setOf("bicycle"),
            "bike" to setOf("bicycle"), "bikes" to setOf("bicycle"), "cyclist" to setOf("bicycle"), "cyclists" to setOf("bicycle"),
            "person" to setOf("person"), "people" to setOf("person"), "pedestrian" to setOf("person"), "pedestrians" to setOf("person"),
            "dog" to setOf("dog"), "dogs" to setOf("dog"), "cat" to setOf("cat"), "horse" to setOf("horse"), "horses" to setOf("horse"),
            "cow" to setOf("cow"), "cows" to setOf("cow"), "bird" to setOf("bird"), "birds" to setOf("bird"),
            "traffic light" to setOf("traffic light"), "traffic lights" to setOf("traffic light"), "stop sign" to setOf("stop sign"), "stop signs" to setOf("stop sign"),
            "animal" to setOf("dog", "cat", "horse", "cow", "sheep", "bear", "bird"), "animals" to setOf("dog", "cat", "horse", "cow", "sheep", "bear", "bird"),
        )

        /**
         * The phone's detector can do it when the request is only a known object, maybe with a side
         * ("a bus", "a person on the right"); any other detail ("a blue truck") needs Gemini.
         */
        fun localTarget(what: String): LocalTarget? {
            var t = what.lowercase().replace(Regex("""[^\p{L}\s]"""), " ").replace(Regex("""\s+"""), " ").trim()
            var side: Int? = null
            for ((re, s) in SIDES) if (re.containsMatchIn(t)) { side = s; t = re.replace(t, " ") }
            t = AHEAD.replace(t, " ").replace(Regex("""\s+"""), " ").trim()
            t = t.replace(ARTICLES, "").trim()
            return NOUNS[t]?.let { LocalTarget(it, side) }
        }

        /** The question that goes with each frame. Ids let one answer cover all tasks at once. */
        fun prompt(tasks: List<WatchTask>, cabin: Boolean): String = buildString {
            append(if (cabin) "This is a frame from a phone camera facing the inside of a car (the driver and cabin; the picture is not mirrored).\n"
                else "This is a frame from a phone camera on a car's windshield, looking at the road ahead. Left and right are as the driver sees them.\n")
            append("For each item below, say whether it is clearly visible in this frame now. Only answer true when you are confident; a similar but different object is false.\n")
            for (t in tasks) append("Item ${t.id}: ${t.what}\n")
            append("For each visible item give where it is (for example 'right side, ahead', 'far left', 'center') and its box.")
        }

        /** JSON schema of the answer (structured output). */
        val SCHEMA: JSONObject = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("items", JSONObject()
                .put("type", "array")
                .put("items", JSONObject().put("type", "object")
                    .put("properties", JSONObject()
                        .put("id", JSONObject().put("type", "integer"))
                        .put("visible", JSONObject().put("type", "boolean"))
                        .put("confidence", JSONObject().put("type", "number").put("description", "0 to 1"))
                        .put("where", JSONObject().put("type", "string"))
                        .put("box_2d", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer"))
                            .put("description", "ymin, xmin, ymax, xmax on a 0-1000 scale"))
                        .put("note", JSONObject().put("type", "string").put("description", "a few words on what was seen")))
                    .put("required", JSONArray().put("id").put("visible")))))
            .put("required", JSONArray().put("items"))

        /** Reads Gemini's answer: the tasks it saw (with confidence >= [MIN_CONFIDENCE]). */
        fun parse(text: String, tasks: List<WatchTask>): List<WatchHit> {
            val o = try { JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()) } catch (_: Exception) { return emptyList() }
            val items = o.optJSONArray("items") ?: return emptyList()
            val byId = tasks.associateBy { it.id }
            return (0 until items.length()).mapNotNull { i ->
                val it = items.optJSONObject(i) ?: return@mapNotNull null
                val t = byId[it.optInt("id", -1)] ?: return@mapNotNull null
                if (!it.optBoolean("visible")) return@mapNotNull null
                if (it.has("confidence") && it.optDouble("confidence", 1.0) < MIN_CONFIDENCE) return@mapNotNull null
                val b = it.optJSONArray("box_2d")?.takeIf { a -> a.length() == 4 }?.let { a ->
                    FloatArray(4) { k -> (a.optDouble(k, 0.0) / 1000.0).toFloat().coerceIn(0f, 1f) }
                }?.takeIf { b -> b[2] > b[0] && b[3] > b[1] }
                WatchHit(t, it.optString("where").ifBlank { b?.let { whereOf((it[1] + it[3]) / 2) } ?: "" }, b, it.optString("note"))
            }
        }

        const val MIN_CONFIDENCE = 0.6

        /** "left side" / "ahead" / "right side" from a box center across the frame (0..1). */
        fun whereOf(centerX: Float): String = when { centerX < 0.4f -> "left side"; centerX > 0.6f -> "right side"; else -> "ahead" }

        /** The spoken alert: short, the thing and where. */
        fun alertText(h: WatchHit): String {
            val what = h.task.what.replaceFirstChar { it.uppercase() }
            val saidSide = Regex("""\b(left|right)\b""").containsMatchIn(h.task.what.lowercase())
            return if (h.where.isBlank() || saidSide) "$what." else "$what, ${h.where}."
        }
    }
}
