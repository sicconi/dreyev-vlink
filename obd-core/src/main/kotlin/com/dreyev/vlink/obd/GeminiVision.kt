package com.dreyev.vlink.obd

import org.json.JSONArray
import org.json.JSONObject

/**
 * Camera pictures to Gemini (REST generateContent with inline JPEGs): a question about what the
 * camera sees ([ask]) and the watch-task check on one frame ([check]). Separate from the voice
 * conversation, so it works the same whether the answer is then spoken by Gemini Live or the
 * phone. [post] is the same as [GeminiAssistant]'s.
 */
class GeminiVision(
    private val apiKey: String,
    private val post: suspend (url: String, body: String, headers: Map<String, String>) -> Pair<Int, String>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A JPEG frame and how many seconds before now it was taken. */
    class Frame(val jpeg: ByteArray, val ageS: Double)

    private val busyUntil = HashMap<String, Long>()
    private val missing = HashSet<String>()
    private var mediaResOk = true
    /** Model that answered last (for the log). */
    var modelName: String = ""; private set
    /** Average answer time of [check], for the delay estimate. */
    var checkMs: Long = 1_500; private set

    /** Answers [question] about [frames] (oldest first) in one or two short spoken sentences. */
    suspend fun ask(question: String, frames: List<Frame>, cabin: Boolean, context: String = ""): String {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", buildString {
            append(if (cabin) "Pictures from the phone's front camera, facing the driver and the car's cabin (not mirrored).\n"
                else "Pictures from the phone camera on the car's windshield, looking at the road ahead. Left and right are as the driver sees them.\n")
            if (frames.size > 1) append("They are in time order; the last one is now.\n")
            if (context.isNotBlank()) append("What the app's own detector and the car report now: $context\n")
            append("The driver asks: $question")
        }))
        for (f in frames) {
            if (frames.size > 1) parts.put(JSONObject().put("text", if (f.ageS < 0.5) "Now:" else "%.0f seconds ago:".format(java.util.Locale.US, f.ageS)))
            parts.put(image(f.jpeg))
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", ASK_SYSTEM))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
        val text = generate(ASK_MODELS, body, json = false)
        return text.trim().ifEmpty { "I couldn't tell from the camera." }
    }

    /** Which of [tasks] [frame] shows. */
    suspend fun check(tasks: List<WatchTask>, frame: ByteArray, cabin: Boolean): List<WatchHit> {
        if (tasks.isEmpty()) return emptyList()
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(image(frame))
                .put(JSONObject().put("text", SceneWatch.prompt(tasks, cabin))))))
        val t0 = clock()
        val text = generate(CHECK_MODELS, body, json = true)
        val ms = clock() - t0
        checkMs = (checkMs * 3 + ms) / 4
        return SceneWatch.parse(text, tasks)
    }

    private fun image(jpeg: ByteArray) = JSONObject().put("inlineData", JSONObject()
        .put("mimeType", "image/jpeg").put("data", java.util.Base64.getEncoder().encodeToString(jpeg)))

    private suspend fun generate(models: List<String>, base: JSONObject, json: Boolean): String {
        val now = clock()
        val order = models.filter { it !in missing }.sortedBy { if ((busyUntil[it] ?: 0) > now) 1 else 0 }
        var lastErr = "no model available"
        for (name in order) {
            var attempt = 0
            while (attempt++ < 2) {
                val body = JSONObject(base.toString())
                val cfg = JSONObject()
                if (json) cfg.put("responseMimeType", "application/json").put("responseSchema", SceneWatch.SCHEMA)
                // Medium detail: far enough to read a building's color, a quarter of the tokens of full detail.
                if (mediaResOk) cfg.put("mediaResolution", "MEDIA_RESOLUTION_MEDIUM")
                if (cfg.length() > 0) body.put("generationConfig", cfg)
                val (code, text) = try {
                    post("${GeminiAssistant.BASE}$name:generateContent", body.toString(), mapOf("x-goog-api-key" to apiKey))
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) { lastErr = e.message ?: e.javaClass.simpleName; busyUntil[name] = clock() + GeminiAssistant.BUSY_MS; break }
                when {
                    code in 200..299 -> {
                        val cand = JSONObject(text).optJSONArray("candidates")?.optJSONObject(0)
                        val parts = cand?.optJSONObject("content")?.optJSONArray("parts") ?: throw GeminiAssistant.AssistantException("Gemini gave no answer (${cand?.optString("finishReason") ?: "blocked"})")
                        modelName = name
                        busyUntil.remove(name)
                        return (0 until parts.length()).map { parts.getJSONObject(it) }.filter { !it.optBoolean("thought") }
                            .joinToString("") { it.optString("text") }
                    }
                    code == 400 && mediaResOk && text.contains("media", ignoreCase = true) -> mediaResOk = false   // retry without it
                    code == 404 -> { missing += name; lastErr = err(text); break }
                    code == 403 || (code == 400 && text.contains("API key", ignoreCase = true)) -> throw GeminiAssistant.AssistantException("Gemini refused the key (${err(text)}).")
                    code == 429 && text.contains("PerDay") -> { busyUntil[name] = clock() + GeminiAssistant.DAY_LIMIT_MS; lastErr = "the free daily limit is used up (billing removes it)"; break }
                    code == 429 || code >= 500 -> { busyUntil[name] = clock() + BUSY_MS; lastErr = err(text); break }
                    else -> throw GeminiAssistant.AssistantException("Gemini error $code: ${err(text)}")
                }
            }
        }
        throw GeminiAssistant.AssistantException("Gemini couldn't look at the camera: $lastErr")
    }

    private fun err(body: String) = try { JSONObject(body).optJSONObject("error")?.optString("message") ?: body.take(160) } catch (_: Exception) { body.take(160) }

    companion object {
        /** Watch checks: the cheapest fast models (one call every 2 s). */
        val CHECK_MODELS = listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-2.5-flash-lite")
        /** Questions: better eyes, one call per question. */
        val ASK_MODELS = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
        /** A busy watch model is skipped for a short while only (checks repeat every few seconds). */
        const val BUSY_MS = 60_000L
        val ASK_SYSTEM = """
            You look through a car's phone camera for the driver, who is driving. Answer what they ask about the pictures in one or two short spoken sentences, no lists or markdown.
            Say only what you can see; if it isn't visible or you aren't sure, say so. Distances and sizes are rough estimates. Never tell the driver to look at the screen.
        """.trimIndent()
    }
}
