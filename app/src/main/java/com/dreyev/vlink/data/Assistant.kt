package com.dreyev.vlink.data

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import com.dreyev.vlink.BuildConfig
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.GeminiAssistant
import com.dreyev.vlink.obd.LocalCommands
import com.dreyev.vlink.obd.TempUnit
import com.dreyev.vlink.obd.UnitSystem
import com.dreyev.vlink.obd.VehicleSnapshot
import com.dreyev.vlink.ui.Tab
import com.dreyev.vlink.ui.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Voice assistant on the phone: Android speech recognition hears the question, [GeminiAssistant]
 * answers it with the car's live data and can switch pages or change settings, and the answer is
 * spoken (TextToSpeech) and shown. Needs GEMINI_API_KEY at build time and the microphone permission.
 */
class Assistant(private val app: VLinkApp) {
    sealed interface State {
        data object Idle : State
        data class Listening(val heard: String = "") : State
        data class Thinking(val question: String) : State
        /** [local]: handled on the phone (no Gemini). */
        data class Answer(val question: String, val answer: String, val via: String = "", val local: Boolean = false) : State
        data class Error(val message: String, val question: String? = null) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private val _pages = MutableSharedFlow<Tab>(extraBufferCapacity = 4)
    /** Pages the assistant asked to show; the dashboard switches to them. */
    val pageRequests: SharedFlow<Tab> = _pages
    /** The page on screen, set by the dashboard (sent with each question). */
    @Volatile var page: Tab = Tab.DRIVE

    val hasKey get() = BuildConfig.GEMINI_API_KEY.isNotEmpty()

    private val gemini = GeminiAssistant(BuildConfig.GEMINI_API_KEY, ::post, ::runTool)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var job: Job? = null
    private val _speaking = MutableStateFlow(false)
    /** The answer is being read aloud (the wake word waits, so the phone doesn't hear itself). */
    val speaking: StateFlow<Boolean> = _speaking
    /**
     * "Hey Drive": the quiet model trained on the driver's voice (confirmed by the on-device recognizer
     * on Android 13+) when it ships and the setting is on; else the recognizer listening all the time.
     */
    private val speechWake by lazy { SpeechWake(app) { rest -> onWakeHeard(rest) } }
    private val modelWake by lazy { WakeWord(app) { rest -> onWakeHeard(rest) } }
    private val hasModel by lazy { WakeWord.available(app) }
    private val hasSpeech by lazy { SpeechWake.available(app) }
    private val useModel get() = hasModel && (app.settings.value.wakeQuiet || !hasSpeech)
    val wakeAvailable by lazy { hasSpeech || hasModel }
    /** The quiet model can be chosen (both ways of listening exist). */
    val wakeChoice by lazy { hasSpeech && hasModel }
    private val wakeRunning get() = speechWake.isRunning || modelWake.isRunning
    /** Another screen uses the microphone (voice samples): "Hey Drive" pauses. */
    val wakeHold = MutableStateFlow(false)
    private val _wakeOn = MutableStateFlow(false)
    /** "Hey Drive" detector is listening right now. */
    val wakeOn: StateFlow<Boolean> = _wakeOn

    /**
     * Start or stop the "Hey Drive" detector. [allowed] = car on and app on screen (from the UI).
     * It also pauses while the assistant listens, thinks or speaks. Main thread.
     */
    fun updateWake(allowed: Boolean) {
        val st = _state.value
        val want = allowed && hasKey && wakeAvailable && app.settings.value.wakeWord && !wakeHold.value &&
            androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            st !is State.Listening && st !is State.Thinking && !_speaking.value
        val model = useModel
        if (want) {
            if (model) { if (speechWake.isRunning) speechWake.stop(); modelWake.start() }
            else { if (modelWake.isRunning) modelWake.stop(); speechWake.start() }
        } else if (wakeRunning) { speechWake.stop(); modelWake.stop() }
        _wakeOn.value = wakeRunning
    }

    /** [rest]: what was said after "Hey Drive" in the same breath, asked right away; else listen for it. */
    private fun onWakeHeard(rest: String) {
        _wakeOn.value = false
        tts?.stop()
        if (rest.length > 2) { warmUpTts(); ask(rest) }
        // Give the wake recognizer a moment to let go of the microphone.
        else { _state.value = State.Listening(); android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (_state.value is State.Listening) listen() }, 300) }
    }

    /** Mic button: start listening, or stop (listening, thinking or speaking). Main thread. */
    fun toggle() {
        when (_state.value) {
            is State.Listening, is State.Thinking -> cancel()
            else -> { tts?.stop(); listen() }
        }
    }

    fun dismiss() { cancel(); _state.value = State.Idle }

    private fun cancel() {
        recognizer?.cancel()
        job?.cancel()
        tts?.stop()
        if (_state.value is State.Listening || _state.value is State.Thinking) _state.value = State.Idle
    }

    private fun listen() {
        if (!hasKey) { _state.value = State.Error("The assistant needs a Gemini API key in the build."); return }
        if (!SpeechRecognizer.isRecognitionAvailable(app)) { _state.value = State.Error("Speech recognition isn't available on this phone."); return }
        warmUpTts()
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(app).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { _state.value = State.Listening() }
            override fun onPartialResults(partial: Bundle?) {
                val heard = best(partial) ?: return
                if (_state.value !is State.Listening) return
                // "Mark this moment" is time-sensitive: act on the partial text, don't wait for the end of speech.
                if (LocalCommands.isMark(heard)) { recognizer?.cancel(); ask(heard); return }
                _state.value = State.Listening(heard)
            }
            override fun onResults(results: Bundle?) {
                val q = best(results)
                if (q.isNullOrBlank()) _state.value = State.Error("I didn't catch that.") else ask(q)
            }
            override fun onError(error: Int) {
                if (_state.value !is State.Listening) return
                _state.value = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> State.Error("I didn't catch that.")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> State.Error("Allow the microphone for dreyev VLink to use the assistant.")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> State.Error("No network for speech recognition.")
                    else -> State.Error("Speech recognition error $error.")
                }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        _state.value = State.Listening()
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
    }

    private fun best(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()

    /** Ask a typed or heard question. */
    fun ask(question: String) {
        job?.cancel()
        LocalCommands.parse(question)?.let { runLocal(question, it); return }
        _state.value = State.Thinking(question)
        job = app.scope.launch {
            val t0 = System.currentTimeMillis()
            try {
                val answer = gemini.ask(question, snapshot())
                AppLog.event("assistant (${gemini.modelName}, ${System.currentTimeMillis() - t0} ms): \"$question\" -> \"$answer\"")
                val ms = System.currentTimeMillis() - t0
                _state.value = State.Answer(question, answer, "${prettyModel(gemini.modelName)} · ${"%.1f".format(Locale.US, ms / 1000.0)} s")
                withContext(Dispatchers.Main) { speak(answer) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.event("assistant error: ${e.message}")
                val msg = if (e is GeminiAssistant.AssistantException) e.message!! else "Couldn't reach Gemini (${e.message ?: e.javaClass.simpleName})."
                _state.value = State.Error(msg, question)
            }
        }
    }

    /** A simple command, done on the phone right away (no network). */
    private fun runLocal(question: String, c: LocalCommands.Command) {
        val t0 = System.currentTimeMillis()
        if (c.tool == "mark_moment") app.maneuvers.mark()   // first, before anything else
        job = app.scope.launch(Dispatchers.Main.immediate) {
            try {
                if (c.tool != "mark_moment") runTool(c.tool, JSONObject(c.args as Map<*, *>))
                val ms = System.currentTimeMillis() - t0
                AppLog.event("assistant (on phone, $ms ms): \"$question\" -> ${c.tool} ${c.args}")
                _state.value = State.Answer(question, c.reply, "On phone · ${"%.1f".format(Locale.US, ms / 1000.0)} s", local = true)
                speak(c.reply)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.event("assistant local error: ${e.message}")
                _state.value = State.Error(e.message ?: "Couldn't do that.", question)
            }
        }
    }

    private fun snapshot(): String {
        val extra = ArrayList<String>()
        extra += "App page on screen: ${page.title}"
        extra += "Trip log recording: ${if (app.trips.recordingFile.value != null) "on" else "off"}"
        val review = app.maneuvers.review.value
        if (review.isNotEmpty()) {
            val fmt = SimpleDateFormat("HH:mm", Locale.US)
            extra += "Maneuver log this drive: ${review.size} events, latest: " + review.takeLast(5).reversed()
                .joinToString("; ") { "${it.event.type.label} at ${fmt.format(Date(it.event.startMs))}" + if (it.objected) " (marked wrong)" else "" }
        }
        app.tpms.info.value.let { i ->
            if (i.ids.size == 4) extra += "TPMS sensor layout known since ${SimpleDateFormat("MMM d", Locale.US).format(Date(i.sinceMs))}" +
                (i.events.lastOrNull()?.let { e -> "; last change ${SimpleDateFormat("MMM d", Locale.US).format(Date(e.timeMs))}: ${e.text}" } ?: "; no changes seen")
        }
        val st = app.settings.value
        extra += "Settings: theme ${st.theme.name.lowercase()}, keep screen on ${onOff(st.keepScreenOn)}, lanes ${onOff(st.visionLanes)}, " +
            "lane lines ${onOff(st.visionLanesDraw)}, lane fill ${onOff(st.visionLaneFill)}, path area ${onOff(st.visionLaneArea)}, " +
            "lanes GPU ${onOff(st.visionGpu)}, accurate detector ${onOff(st.visionAccurate)}, event clips ${onOff(st.eventClips)}, satellite map ${onOff(st.mapSatellite)}"
        extra += "Phone time: ${SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())}"
        return VehicleSnapshot.describe(app.store.state.value, st.units, extra = extra)
    }

    /** "gemini-3.5-flash-lite" -> "3.5 Flash Lite". */
    private fun prettyModel(id: String) = id.removePrefix("gemini-").split('-')
        .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

    private fun onOff(v: Boolean) = if (v) "on" else "off"

    private suspend fun runTool(name: String, args: JSONObject): JSONObject {
        val ok = JSONObject().put("ok", true)
        when (name) {
            "show_page" -> {
                val p = args.optString("page")
                val tab = Tab.entries.firstOrNull { it.name.equals(p, true) } ?: throw IllegalArgumentException("Unknown page $p")
                _pages.emit(tab)
                page = tab
                return ok.put("page", tab.title)
            }
            "change_setting" -> {
                val setting = args.optString("setting")
                val value = args.optString("value").trim().lowercase()
                val repo = app.settingsRepo
                fun bool(): Boolean = when (value) {
                    "on", "true", "yes", "enable", "enabled", "show" -> true
                    "off", "false", "no", "disable", "disabled", "hide" -> false
                    else -> throw IllegalArgumentException("$setting takes on or off")
                }
                when (setting) {
                    "units" -> repo.setUnitSystem(when (value) {
                        "metric" -> UnitSystem.METRIC; "imperial", "us" -> UnitSystem.IMPERIAL
                        else -> throw IllegalArgumentException("units takes metric or imperial") })
                    "temperature" -> repo.setTempUnit(when (value) {
                        "c", "celsius" -> TempUnit.C; "f", "fahrenheit" -> TempUnit.F
                        else -> throw IllegalArgumentException("temperature takes C or F") })
                    "theme" -> repo.setTheme(ThemeMode.entries.firstOrNull { it.name.equals(value, true) }
                        ?: throw IllegalArgumentException("theme takes dark, light or system"))
                    "keep_screen_on" -> repo.setKeepScreenOn(bool())
                    "lanes" -> repo.setVisionLanes(bool())
                    "lane_lines" -> repo.setVisionLanesDraw(bool())
                    "lane_fill" -> repo.setVisionLaneFill(bool())
                    "path_area" -> repo.setVisionLaneArea(bool())
                    "lanes_gpu" -> repo.setVisionGpu(bool())
                    "accurate_detector" -> repo.setVisionAccurate(bool())
                    "event_clips" -> repo.setEventClips(bool())
                    "satellite_map" -> repo.setMapSatellite(bool())
                    "wake_word" -> repo.setWakeWord(bool())
                    else -> throw IllegalArgumentException("Unknown setting $setting")
                }
                return ok.put("setting", setting).put("value", value)
            }
            "mark_moment" -> { app.maneuvers.mark(); return ok }
            "trip_recording" -> {
                val start = args.optString("action") == "start"
                val running = app.trips.recordingFile.value != null
                if (start != running) app.trips.toggle()
                return ok.put("recording", start).put("already", start == running)
            }
            else -> throw IllegalArgumentException("Unknown tool $name")
        }
    }

    private suspend fun post(url: String, body: String, headers: Map<String, String>): Pair<Int, String> = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 6_000
            c.readTimeout = 12_000 // an overloaded model can hang; the next one is tried
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // Lets a key restricted to this Android app work (Cloud console: Android apps restriction).
            c.setRequestProperty("X-Android-Package", app.packageName)
            signingSha1()?.let { c.setRequestProperty("X-Android-Cert", it) }
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            code to text
        } finally { c.disconnect() }
    }

    private val sha1 by lazy {
        try {
            val info = app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            val cert = info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray() ?: return@lazy null
            java.security.MessageDigest.getInstance("SHA-1").digest(cert).joinToString("") { "%02X".format(it) }
        } catch (_: Exception) { null }
    }
    private fun signingSha1(): String? = sha1

    private fun warmUpTts() {
        if (tts != null) return
        tts = TextToSpeech(app) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) { _speaking.value = true }
                override fun onDone(id: String?) { _speaking.value = false }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { _speaking.value = false }
                override fun onStop(id: String?, interrupted: Boolean) { _speaking.value = false }
            })
            pendingSpeech?.let { pendingSpeech = null; speak(it) }
        }
    }

    private fun speak(text: String) {
        val t = tts ?: return
        if (!ttsReady) { pendingSpeech = text; return }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer")
    }
}
