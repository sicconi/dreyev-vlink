package com.dreyev.vlink.obd

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Spoken answers from the Gemini Live API (one WebSocket session, kept open during a "Hey Drive"
 * conversation). The question goes in as text (the phone's recognizer already heard it, and quick
 * commands never get here); the answer comes back as Gemini's own voice (24 kHz 16-bit PCM,
 * streamed to [ask]'s onAudio as it arrives) plus its transcript for the panel. Tools are the same
 * as [GeminiAssistant]'s, answered through [onTool].
 *
 * [connect] opens a WebSocket (the app uses OkHttp; tests a fake). Models are tried in order; one
 * that fails to start is skipped for [BUSY_MS]. Any failure throws [LiveException], and the app
 * then answers the old way (REST + the phone's voice).
 */
class GeminiLive(
    private val apiKey: String,
    private val connect: (url: String, listener: Listener) -> Socket,
    private val onTool: suspend (name: String, args: JSONObject) -> JSONObject,
    private val models: List<String> = MODELS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val voice: String? = null,
) {
    interface Socket { fun send(text: String): Boolean; fun close() }
    interface Listener {
        fun onMessage(text: String)
        fun onClosed(code: Int, reason: String)
        fun onFailure(error: Throwable)
    }
    class LiveException(message: String) : Exception(message)

    /** What came back: the words (Gemini's transcript of its own speech) and whether any audio did. */
    data class Reply(val text: String, val audioBytes: Int, val model: String, val tools: List<String>)

    private sealed interface Event {
        data class Msg(val json: JSONObject) : Event
        data class Closed(val why: String) : Event
    }

    private var socket: Socket? = null
    private var events = Channel<Event>(Channel.UNLIMITED)
    private var lastUse = 0L
    private var modelIdx = -1
    private val busyUntil = HashMap<String, Long>()
    @Volatile private var open = false
    /** Every model failed to start: don't try again (and make the driver wait) until then. */
    private var downUntil = 0L
    private var downWhy = ""

    /** The model of the open session (for the panel). */
    val modelName: String? get() = if (modelIdx >= 0) models[modelIdx] else null

    /** Ask [question] with the car's [snapshot]; [onAudio] gets the spoken answer's PCM as it streams. */
    suspend fun ask(question: String, snapshot: String, onAudio: (ByteArray) -> Unit): Reply {
        if (apiKey.isEmpty()) throw LiveException("no Gemini key")
        if (downUntil > clock()) throw LiveException(downWhy)
        if (open && clock() - lastUse > IDLE_MS) close()
        // Anything still queued belongs to an earlier turn (an answer cut short, a reply after a
        // tool call): drop it, or it would be taken as this question's answer (Dec 2026 log:
        // answers ran one question behind after a tool call).
        if (open) {
            while (true) {
                val old = events.tryReceive().getOrNull() ?: break
                if (old is Event.Closed) { open = false; break }
            }
        }
        if (!open) start()
        lastUse = clock()
        val turn = JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("text", "Vehicle data now:\n$snapshot"))
                .put(JSONObject().put("text", question)))))
            .put("turnComplete", true))
        if (socket?.send(turn.toString()) != true) { close(); throw LiveException("connection lost") }
        val words = StringBuilder()
        var bytes = 0
        val tools = ArrayList<String>()
        var first = true
        // After a tool call the model may end its turn before it has the tool's result, then
        // speak again once it does: wait for that second part too (up to [AFTER_TOOL_MS]).
        var awaitingAfterTool = false
        var completedOnce = false
        while (true) {
            val ev = withTimeoutOrNull(if (first) FIRST_MS else if (completedOnce) AFTER_TOOL_MS else NEXT_MS) { events.receive() }
                ?: run {
                    if (completedOnce) return Reply(words.toString().replace(Regex("\\s+"), " ").trim(), bytes, models[modelIdx], tools)
                    close(); throw LiveException("no answer in time")
                }
            first = false
            when (ev) {
                is Event.Closed -> { open = false; throw LiveException("closed: ${ev.why}") }
                is Event.Msg -> {
                    val m = ev.json
                    m.optJSONObject("goAway")?.let { open = false }   // finish this turn; the next one reconnects
                    m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                        val out = JSONArray()
                        for (i in 0 until calls.length()) {
                            val c = calls.getJSONObject(i)
                            val name = c.optString("name")
                            tools += name
                            val res = try { onTool(name, c.optJSONObject("args") ?: JSONObject()) }
                                catch (e: Exception) { JSONObject().put("error", e.message ?: e.javaClass.simpleName) }
                            out.put(JSONObject().put("id", c.optString("id")).put("name", name).put("response", res))
                        }
                        socket?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", out)).toString())
                        awaitingAfterTool = true
                    }
                    val sc = m.optJSONObject("serverContent") ?: continue
                    if (sc.has("modelTurn") || sc.has("outputTranscription")) awaitingAfterTool = false
                    sc.optJSONObject("outputTranscription")?.optString("text")?.let { words.append(it) }
                    sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                        for (i in 0 until parts.length()) {
                            val p = parts.getJSONObject(i)
                            val data = p.optJSONObject("inlineData")
                            if (data != null && data.optString("mimeType").startsWith("audio/")) {
                                val pcm = Base64.getDecoder().decode(data.optString("data"))
                                bytes += pcm.size
                                onAudio(pcm)
                            } else if (p.has("text") && !p.optBoolean("thought") && words.isEmpty()) {
                                // Some models send text parts too; the transcript is preferred.
                                words.append(p.optString("text"))
                            }
                        }
                    }
                    if (sc.optBoolean("turnComplete")) {
                        lastUse = clock()
                        // The turn ended with a tool call and nothing said since its result: more is coming.
                        if (awaitingAfterTool && !completedOnce) { completedOnce = true; continue }
                        val text = words.toString().replace(Regex("\\s+"), " ").trim()
                        return Reply(text, bytes, models[modelIdx], tools)
                    }
                }
            }
        }
    }

    /** End the session (conversation over, or the app is closing). */
    fun close() {
        open = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private suspend fun start() {
        var lastError = "no Live model available"
        for (i in models.indices) {
            val m = models[i]
            if ((busyUntil[m] ?: 0L) > clock()) continue
            events = Channel(Channel.UNLIMITED)
            val ch = events
            val s = try {
                connect(URL + "?key=" + apiKey, object : Listener {
                    override fun onMessage(text: String) { try { ch.trySend(Event.Msg(JSONObject(text))) } catch (_: Exception) {} }
                    override fun onClosed(code: Int, reason: String) { ch.trySend(Event.Closed("$code $reason".trim())) }
                    override fun onFailure(error: Throwable) { ch.trySend(Event.Closed(error.message ?: error.javaClass.simpleName)) }
                })
            } catch (e: Exception) { lastError = e.message ?: "connect failed"; continue }
            if (!s.send(setup(m).toString())) { lastError = "send failed"; s.close(); continue }
            val ok = withTimeoutOrNull(SETUP_MS) {
                var r: Boolean? = null
                while (r == null) {
                    when (val ev = ch.receive()) {
                        is Event.Closed -> { lastError = ev.why; r = false }
                        is Event.Msg -> if (ev.json.has("setupComplete")) r = true
                    }
                }
                r
            } ?: run { lastError = "setup timed out"; false }
            if (ok) { socket = s; modelIdx = i; open = true; return }
            s.close()
            busyUntil[m] = clock() + BUSY_MS
        }
        downUntil = clock() + DOWN_MS; downWhy = lastError
        throw LiveException(lastError)
    }

    private fun setup(model: String): JSONObject {
        val gen = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        voice?.let { gen.put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", it)))) }
        return JSONObject().put("setup", JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", gen)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", GeminiAssistant.SYSTEM))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", GeminiAssistant.TOOLS)))
            .put("outputAudioTranscription", JSONObject())
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject())))
    }

    companion object {
        const val URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        /** Newest first (Dec 2026 list of models that support the Live API). */
        val MODELS = listOf("gemini-4-live", "gemini-3.8-live", "gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-latest")
        const val SETUP_MS = 5_000L
        /** First reply to a question; after that each message must follow within [NEXT_MS]. */
        const val FIRST_MS = 8_000L
        const val NEXT_MS = 10_000L
        /** After a tool call's turn ended: how long to wait for the model to speak again. */
        const val AFTER_TOOL_MS = 2_500L
        /** A session idle this long is closed and the next question opens a new one. */
        const val IDLE_MS = 120_000L
        const val BUSY_MS = 5 * 60_000L
        const val DOWN_MS = 2 * 60_000L
        /** Output audio format. */
        const val SAMPLE_RATE = 24_000
    }
}
