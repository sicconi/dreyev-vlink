package com.dreyev.vlink.obd

import org.json.JSONArray
import org.json.JSONObject

/**
 * The voice assistant's conversation with Gemini (REST generateContent with function calling).
 *
 * Each question goes with a fresh snapshot of the car ([VehicleSnapshot]) and the tools the app
 * offers (switch page, change a setting, ...). When Gemini calls a tool, [onTool] runs it and its
 * result goes back, until Gemini answers in words. The model's own turns are kept exactly as
 * returned (thought signatures included), as the API requires for multi-step tool use.
 *
 * [post] sends a JSON body to a URL and returns (HTTP status, body); the app does it with
 * HttpURLConnection, tests with a fake.
 */
class GeminiAssistant(
    private val apiKey: String,
    private val post: suspend (url: String, body: String, headers: Map<String, String>) -> Pair<Int, String>,
    private val onTool: suspend (name: String, args: JSONObject) -> JSONObject,
    private val models: List<String> = MODELS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Models that were overloaded, timed out or out of quota, until when they are skipped. */
    private val busyUntil = HashMap<String, Long>()
    private val history = JSONArray()
    private var model = 0
    private var used = 0
    private var thinkingOk = true

    /** Model that answered last (for the log). */
    val modelName get() = models[used]

    fun reset() { while (history.length() > 0) history.remove(history.length() - 1) }

    /** Ask [question] with the car's state [snapshot]; returns the spoken answer. */
    suspend fun ask(question: String, snapshot: String): String {
        trim()
        history.put(JSONObject().put("role", "user").put("parts", JSONArray()
            .put(JSONObject().put("text", "Vehicle data now:\n$snapshot"))
            .put(JSONObject().put("text", question))))
        repeat(MAX_STEPS) {
            val content = generate()
            history.put(content)
            val parts = content.optJSONArray("parts") ?: JSONArray()
            val calls = (0 until parts.length()).map { parts.getJSONObject(it) }.mapNotNull { it.optJSONObject("functionCall") }
            if (calls.isEmpty()) {
                val text = (0 until parts.length()).map { parts.getJSONObject(it) }
                    .filter { !it.optBoolean("thought") }.mapNotNull { it.optString("text").takeIf { t -> t.isNotBlank() } }
                    .joinToString(" ").trim()
                return text.ifEmpty { "Done." }
            }
            val answers = JSONArray()
            for (c in calls) {
                val name = c.getString("name")
                val result = try { onTool(name, c.optJSONObject("args") ?: JSONObject()) }
                catch (e: Exception) { JSONObject().put("error", e.message ?: e.javaClass.simpleName) }
                val fr = JSONObject().put("name", name).put("response", result)
                c.optString("id").takeIf { it.isNotEmpty() }?.let { fr.put("id", it) }
                answers.put(JSONObject().put("functionResponse", fr))
            }
            history.put(JSONObject().put("role", "user").put("parts", answers))
        }
        return "Sorry, that took too many steps."
    }

    /** Keeps the last few exchanges; older vehicle snapshots are dropped with them. */
    private fun trim() {
        // Start of each exchange = a user turn whose first part is a snapshot.
        val starts = (0 until history.length()).filter {
            val h = history.getJSONObject(it)
            h.optString("role") == "user" && h.optJSONArray("parts")?.optJSONObject(0)?.has("text") == true
        }
        if (starts.size >= KEEP_EXCHANGES) {
            val cut = starts[starts.size - KEEP_EXCHANGES + 1]
            repeat(cut) { history.remove(0) }
        }
    }

    private suspend fun generate(): JSONObject {
        var lastErr = ""
        var busy = false
        var dailyLimit = false
        var offline: Exception? = null
        // [model] is the first model known to exist. Models that were busy a moment ago are
        // tried last, so an overloaded newest model doesn't cost a timeout on every question.
        val now = clock()
        val order = (model until models.size).sortedBy { if ((busyUntil[models[it]] ?: 0) > now) 1 else 0 }
        var k = 0
        while (k < order.size) {
            val i = order[k]
            val name = models[i]
            val body = request(name, thinkingOk)
            val (code, text) = try {
                post("$BASE$name:generateContent", body.toString(), mapOf("x-goog-api-key" to apiKey))
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                // Timed out or no connection: treat like a busy model and try the next.
                offline = e; busyUntil[name] = clock() + BUSY_MS; k++; continue
            }
            when {
                code in 200..299 -> {
                    val cand = JSONObject(text).optJSONArray("candidates")?.optJSONObject(0)
                    val content = cand?.optJSONObject("content")
                    if (content == null) {
                        val why = cand?.optString("finishReason") ?: JSONObject(text).optJSONObject("promptFeedback")?.optString("blockReason") ?: "no answer"
                        throw AssistantException("Gemini gave no answer ($why)")
                    }
                    if (!content.has("role")) content.put("role", "model")
                    if (!content.has("parts")) content.put("parts", JSONArray())
                    busyUntil.remove(name)
                    used = i
                    return content
                }
                // Unknown model id (retired or not yet on this key): skip it from now on.
                code == 404 -> { lastErr = errorText(text); if (i == model) model++; k++ }
                // An option this model doesn't take: retry without the thinking setting.
                code == 400 && thinkingOk && text.contains("thinking", ignoreCase = true) -> thinkingOk = false
                code == 400 && text.contains("API key", ignoreCase = true) -> throw AssistantException("The Gemini API key was refused. Check it in the build settings.")
                code == 403 -> throw AssistantException("Gemini refused the key (${errorText(text)}).")
                // Overloaded or out of quota on this model: try the next one.
                // The free tier allows a few requests per model per day: skip that model for an hour.
                code == 429 && text.contains("PerDay") -> { lastErr = errorText(text); dailyLimit = true; busyUntil[name] = clock() + DAY_LIMIT_MS; k++ }
                code == 429 || code >= 500 -> { lastErr = errorText(text); busy = true; busyUntil[name] = clock() + BUSY_MS; k++ }
                else -> throw AssistantException("Gemini error $code: ${errorText(text)}")
            }
        }
        if (model >= models.size) model = 0
        if (busy) throw AssistantException("Gemini is busy right now. Try again in a minute.")
        if (dailyLimit) throw AssistantException("Gemini's free daily limit is used up. It resets at midnight Pacific time; turning on billing for the key removes the limit.")
        offline?.let { throw AssistantException("Couldn't reach Gemini (${it.message ?: it.javaClass.simpleName}).") }
        throw AssistantException("No Gemini model answered: $lastErr")
    }

    private fun errorText(body: String): String =
        try { JSONObject(body).optJSONObject("error")?.optString("message") ?: body.take(160) } catch (_: Exception) { body.take(160) }

    private fun request(model: String, thinking: Boolean): JSONObject {
        val req = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("contents", history)
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", TOOLS)))
        if (thinking) req.put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", "low")))
        return req
    }

    class AssistantException(message: String) : Exception(message)

    companion object {
        const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
        /** Newest Flash first; the next is tried if a model is unknown, overloaded or too slow. */
        val MODELS = listOf("gemini-3.8-flash", "gemini-3.7-flash", "gemini-3.6-flash", "gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
        /** How long an overloaded model goes to the back of the line. */
        const val BUSY_MS = 5 * 60_000L
        /** A model whose free daily quota is used up is skipped this long. */
        const val DAY_LIMIT_MS = 60 * 60_000L
        const val MAX_STEPS = 5
        const val KEEP_EXCHANGES = 4

        val PAGES = listOf("drive", "dynamics", "tires", "vehicle", "map", "camera")
        val SETTINGS = mapOf(
            "units" to "metric or imperial",
            "temperature" to "C or F",
            "theme" to "dark, light or system",
            "keep_screen_on" to "on or off (keep the screen on while the car is on)",
            "lanes" to "on or off (camera page lane detection)",
            "lane_lines" to "on or off (draw the lane lines)",
            "lane_fill" to "on or off (green shading of our lane)",
            "path_area" to "on or off (amber shading of the in-path area)",
            "lanes_gpu" to "on or off (run lane detection on the GPU)",
            "accurate_detector" to "on or off (slower, more accurate vehicle detector)",
            "event_clips" to "on or off (rear camera clip around each maneuver)",
            "satellite_map" to "on or off",
            "wake_word" to "on or off (listen for \"Hey Drive\" while the car is on)",
        )

        private fun str(desc: String, enum: List<String>? = null) = JSONObject().put("type", "string").put("description", desc)
            .also { o -> enum?.let { o.put("enum", JSONArray(it)) } }

        val TOOLS: JSONArray = JSONArray()
            .put(JSONObject().put("name", "show_page").put("description", "Switch the dashboard to a page. Drive: speed, power, efficiency. Dynamics: G-force, steering, pedals, maneuver log. Tires: pressures and temperatures. Vehicle: VIN, battery, GPS, trip recording. Map: route and maneuver pins. Camera: vehicles and lanes ahead.")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("page", str("The page", PAGES))).put("required", JSONArray().put("page"))))
            .put(JSONObject().put("name", "change_setting").put("description", "Change an app setting. Settings and values: " + SETTINGS.entries.joinToString("; ") { "${it.key} = ${it.value}" })
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("setting", str("Which setting", SETTINGS.keys.toList()))
                    .put("value", str("New value, as listed for that setting")))
                    .put("required", JSONArray().put("setting").put("value"))))
            .put(JSONObject().put("name", "mark_moment").put("description", "Mark this moment in the maneuver log (the passenger noticed something the app should look at).")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())))
            .put(JSONObject().put("name", "average_speed").put("description", "Average speed check for section speed cameras: start it at the highway entrance, stop it at the exit, or just read the status (the 'Average speed check' line).")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("action", str("start, stop or status", listOf("start", "stop", "status")))).put("required", JSONArray().put("action"))))
            .put(JSONObject().put("name", "camera_look").put("description", "Look through the phone's camera to answer a question about what can be seen: colors, signs, buildings, vehicles, text, the scene. Road camera by default; the cabin (front, selfie) camera only when the driver asks about themselves or the inside of the car. Returns the answer to say.")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("question", str("The driver's question, complete"))
                    .put("camera", str("road or cabin", listOf("road", "cabin")))
                    .put("seconds_ago", JSONObject().put("type", "number").put("description", "0 for now; up to 10 for something just passed (\"what was that sign?\")")))
                    .put("required", JSONArray().put("question"))))
            .put(JSONObject().put("name", "watch_for").put("description", "Keep watching the camera and alert the driver when something appears (\"tell me when you see a large blue building on the right\"). At most 3 at once; each ends after 10 minutes. Stops at the first match unless the driver says every/each/all.")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("what", str("What to look for, with every detail the driver gave (color, size, shape, side), e.g. 'large blue building on the right'"))
                    .put("every", JSONObject().put("type", "boolean").put("description", "true when the driver wants every match (every, each, all), not just the first"))
                    .put("camera", str("road (default) or cabin", listOf("road", "cabin"))))
                    .put("required", JSONArray().put("what"))))
            .put(JSONObject().put("name", "stop_watching").put("description", "Stop watching for something (or for everything when 'what' is empty).")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("what", str("Which watch to stop, in the driver's words; empty for all")))))
            .put(JSONObject().put("name", "trip_recording").put("description", "Start or stop recording the trip log (CSV of all signals).")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("action", str("start or stop", listOf("start", "stop")))).put("required", JSONArray().put("action"))))

        val SYSTEM = """
            You are the voice assistant of the dreyev VLink car dashboard app. The driver talks to you while driving, so:
            - Answer in the language of the question, in one or two short spoken sentences. No lists, no markdown, no emojis. Round numbers sensibly.
            - Use the vehicle data that comes with each question; it is live from the car's OBD adapter and the phone. Give values in the units it uses. The source tags mean: OBD = standard car data, MFR = manufacturer-specific car data, PHONE = phone sensors, EST = calculated by the app.
            - If a value isn't in the data, say the app can't read it from this car. Never invent readings.
            - To switch pages, change settings, mark a moment or start/stop the trip log, call the tools, then confirm in a few words.
            - The "Camera" lines are what the phone's road camera sees right now (object type, our lane or left/right, rough distance, time to collision, cut-ins). Use them for questions about traffic, vehicles, people or signs ahead; say distances are estimates. If the camera isn't running, say it runs while the Camera page is open or during a trip with the Road camera setting on.
            - For questions about what the camera shows (colors, signs, buildings, text, "what was that?"), call camera_look and say its answer. To be alerted later when something appears, call watch_for, then confirm in a few words and say how late alerts may be (the tool gives the delay). The "Watching" line lists the active watches.
            - You may explain what a value means or whether it is normal, briefly. For anything about safety, tell them to stop safely first. Never encourage looking at the screen while driving.
        """.trimIndent()
    }
}
