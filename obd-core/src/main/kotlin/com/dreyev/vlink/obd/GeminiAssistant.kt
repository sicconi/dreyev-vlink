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
) {
    private val history = JSONArray()
    private var model = 0
    private var thinkingOk = true

    /** Model that answered last (for the log). */
    val modelName get() = models[model]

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
        while (model < models.size) {
            val body = request(models[model], thinkingOk)
            val (code, text) = post("$BASE${models[model]}:generateContent", body.toString(), mapOf("x-goog-api-key" to apiKey))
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
                    return content
                }
                // Unknown model id (retired or not yet on this key): try the next one.
                code == 404 -> { lastErr = errorText(text); model++ }
                // An option this model doesn't take: retry without the thinking setting.
                code == 400 && thinkingOk && text.contains("thinking", ignoreCase = true) -> thinkingOk = false
                code == 400 && text.contains("API key", ignoreCase = true) -> throw AssistantException("The Gemini API key was refused. Check it in the build settings.")
                code == 403 -> throw AssistantException("Gemini refused the key (${errorText(text)}).")
                code == 429 -> throw AssistantException("Gemini is busy or the free quota is used up. Try again in a minute.")
                else -> throw AssistantException("Gemini error $code: ${errorText(text)}")
            }
        }
        model = 0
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
        /** Newest Flash first; the next is tried if a model id is unknown to the API. */
        val MODELS = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-2.5-flash")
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
            .put(JSONObject().put("name", "trip_recording").put("description", "Start or stop recording the trip log (CSV of all signals).")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("action", str("start or stop", listOf("start", "stop")))).put("required", JSONArray().put("action"))))

        val SYSTEM = """
            You are the voice assistant of the dreyev VLink car dashboard app. The driver talks to you while driving, so:
            - Answer in the language of the question, in one or two short spoken sentences. No lists, no markdown, no emojis. Round numbers sensibly.
            - Use the vehicle data that comes with each question; it is live from the car's OBD adapter and the phone. Give values in the units it uses. The source tags mean: OBD = standard car data, MFR = manufacturer-specific car data, PHONE = phone sensors, EST = calculated by the app.
            - If a value isn't in the data, say the app can't read it from this car. Never invent readings.
            - To switch pages, change settings, mark a moment or start/stop the trip log, call the tools, then confirm in a few words.
            - You may explain what a value means or whether it is normal, briefly. For anything about safety, tell them to stop safely first. Never encourage looking at the screen while driving.
        """.trimIndent()
    }
}
