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
 * spoken (TextToSpeech) and shown. Needs the microphone permission. Without Gemini ([Edition.gemini],
 * the public app) it does the on-phone commands only.
 */
class Assistant(private val app: VLinkApp) {
    sealed interface State {
        data object Idle : State
        /** [followUp]: the "Hey Drive" conversation is still open, no need to say it again. */
        data class Listening(val heard: String = "", val followUp: Boolean = false, val previous: String = "", val quiet: Boolean = false) : State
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
    /** Switch the dashboard to [tab] (from the guide). */
    fun showPage(tab: Tab) { _pages.tryEmit(tab) }
    /** The page on screen, set by the dashboard (sent with each question). */
    @Volatile var page: Tab = Tab.DRIVE

    val hasKey get() = Edition.gemini

    private val gemini = GeminiAssistant(BuildConfig.GEMINI_API_KEY, ::post, ::runTool)
    /** Gemini Live: Gemini's own voice, one session per conversation. The old path is the fallback. */
    private val live = com.dreyev.vlink.obd.GeminiLive(BuildConfig.GEMINI_API_KEY, LiveSocketFactory(app.packageName) { signingSha1() }::connect, ::runTool)
    private val player = LivePlayer()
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
        val want = allowed && wakeAvailable && app.settings.value.wakeWord && !wakeHold.value &&
            androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            st !is State.Listening && st !is State.Thinking && !_speaking.value
        val model = useModel
        if (want) {
            if (model) { if (speechWake.isRunning) speechWake.stop(); modelWake.start() }
            else { if (modelWake.isRunning) modelWake.stop(); speechWake.start() }
        } else if (wakeRunning) { speechWake.stop(); modelWake.stop() }
        if (_wakeOn.value != wakeRunning) AppLog.event("assistant: wake listening ${if (wakeRunning) "on (${if (model) "voice model" else "recognizer loop"})" else "off (state ${st.javaClass.simpleName})"}")
        _wakeOn.value = wakeRunning
    }

    /** [rest]: what was said after "Hey Drive" in the same breath, asked right away; else listen for it. */
    private fun onWakeHeard(rest: String) {
        AppLog.event("assistant: woke" + if (rest.isNotBlank()) " with \"${rest.take(40)}\"" else "")
        _wakeOn.value = false
        tts?.stop(); stopLive()
        convo = true; heardInSession = false; wakeSession = true
        if (rest.length > 2) { warmUpTts(); ask(rest) }
        // Give the wake recognizer a moment to let go of the microphone.
        // A short soft tick of our own and the "Listening" panel at once (the recognizer's own
        // beep stays muted): Dec 2026, with no sign at all it looked as if Hey Drive hadn't worked,
        // and false wakes are now rare enough (louder speech needed) to show.
        else {
            windowUntil = System.currentTimeMillis() + WAKE_WINDOW_MS
            wakeTick()
            _state.value = State.Listening(); main.postDelayed({ if (_state.value is State.Listening) listen(quiet = true, panel = true) }, 300)
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** A "Hey Drive" conversation is open: after each answer the assistant listens again for [FOLLOW_MS]. */
    private var convo = false
    /** Something was said since the last start of listening. */
    private var heardInSession = false
    /** This listening was opened by "Hey Drive" (not by a follow-up or the mic button). */
    private var wakeSession = false
    private val emptyWakes = ArrayDeque<Long>()
    /** Listening stays open (restarted quietly if the recognizer gives up early) until this time. */
    private var windowUntil = 0L

    /** The recognizer stopped with nothing heard: listen again if the window is still open. */
    private fun keepListening(followUp: Boolean, quiet: Boolean): Boolean {
        if (!convo || heardInSession || System.currentTimeMillis() >= windowUntil - 500) return false
        main.postDelayed({ if (convo && _state.value is State.Listening) listen(followUp, quiet, restart = true) }, 100)
        return true
    }
    /** Shown small while listening for a follow-up. */
    private var lastAnswer = ""
    private val followTimeout = Runnable {
        if (_state.value is State.Listening && !heardInSession) { AppLog.event("assistant: follow-up window closed"); endConvo() }
    }

    /** Close the conversation quietly and go back to waiting for "Hey Drive". */
    private fun endConvo() {
        AppLog.event("assistant: conversation closed, back to waiting for Hey Drive")
        convo = false
        live.close()
        main.removeCallbacks(followTimeout)
        recognizer?.cancel()
        if (_state.value is State.Listening) _state.value = State.Idle
    }

    /** "Hey Drive" opened listening but nothing was said: likely a false wake. Two in a minute -> stricter for 10 min. */
    private fun emptyWake() {
        val now = System.currentTimeMillis()
        emptyWakes.addLast(now); while (emptyWakes.isNotEmpty() && now - emptyWakes.first() > 60_000) emptyWakes.removeFirst()
        AppLog.event("assistant: nothing said after the wake (${emptyWakes.size} in the last minute)")
        if (emptyWakes.size >= 2) { modelWake.strictFor(10 * 60_000L); emptyWakes.clear() }
    }

    /** After an answer has been read out: listen again while the conversation is open. Main thread. */
    private fun afterSpeech() {
        val a = _state.value
        if (convo && a is State.Answer) { tts?.stop(); lastAnswer = a.answer; listen(followUp = true) }
    }

    /** Mic button: start listening, or stop (listening, thinking or speaking). Main thread. */
    fun toggle() {
        when (_state.value) {
            is State.Listening, is State.Thinking -> cancel()
            else -> { tts?.stop(); stopLive(); convo = false; listen() }
        }
    }

    fun dismiss() { convo = false; main.removeCallbacks(followTimeout); cancel(); live.close(); _state.value = State.Idle }

    private fun cancel() {
        recognizer?.cancel()
        job?.cancel()
        tts?.stop()
        stopLive()
        if (_state.value is State.Listening || _state.value is State.Thinking) _state.value = State.Idle
    }

    /** [quiet]: recognizer beep muted and, unless [panel], no panel until speech starts. */
    private fun listen(followUp: Boolean = false, quiet: Boolean = false, restart: Boolean = false, retried: Boolean = false, panel: Boolean = false) {
        var silent = quiet && !panel
        if (!SpeechRecognizer.isRecognitionAvailable(app)) { _state.value = State.Error("Speech recognition isn't available on this phone."); return }
        warmUpTts()
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(app).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { _state.value = State.Listening(followUp = followUp, previous = if (followUp) lastAnswer else "", quiet = silent) }
            override fun onPartialResults(partial: Bundle?) {
                val heard = best(partial) ?: return
                if (_state.value !is State.Listening) return
                // "Mark this moment" is time-sensitive: act on the partial text, don't wait for the end of speech.
                heardInSession = true; main.removeCallbacks(followTimeout)
                if (LocalCommands.isMark(heard)) { recognizer?.cancel(); ask(heard); return }
                _state.value = State.Listening(heard, followUp, if (followUp) lastAnswer else "")
            }
            override fun onResults(results: Bundle?) {
                main.removeCallbacks(followTimeout)
                val q = best(results)
                if (!q.isNullOrBlank()) { heardInSession = true; wakeSession = false; ask(q) }
                else if (convo) { if (keepListening(followUp, silent)) return; if (wakeSession) emptyWake(); endConvo() }
                else _state.value = State.Error("I didn't catch that.")
            }
            override fun onError(error: Int) {
                if (_state.value !is State.Listening) return
                // The speech service dropped this client (11), or it's stuck (5, 8): a used-up
                // recognizer never recovers, so make a fresh one and try once more.
                if (error == ERROR_SERVER_DISCONNECTED || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    AppLog.event("assistant: recognizer error $error, starting a fresh one" + if (retried) " (again: giving up)" else "")
                    try { recognizer?.destroy() } catch (_: Exception) {}
                    recognizer = null
                    if (!retried) { main.postDelayed({ if (_state.value is State.Listening) listen(followUp, silent || panel, restart = true, retried = true, panel = panel) }, 400); return }
                }
                main.removeCallbacks(followTimeout)
                // In a "Hey Drive" conversation, silence just closes it (no error card, back to quiet listening).
                if (convo && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    if (keepListening(followUp, silent)) return
                    if (wakeSession && !heardInSession) emptyWake()
                    endConvo(); return
                }
                convo = false
                _state.value = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> State.Error("I didn't catch that.")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> State.Error("Allow the microphone for dreyev VLink to use the assistant.")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> State.Error("No network for speech recognition.")
                    else -> State.Error("Speech recognition error $error.")
                }
            }
            override fun onBeginningOfSpeech() {
                if (silent) { silent = false; (_state.value as? State.Listening)?.let { _state.value = it.copy(quiet = false) } }
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        _state.value = State.Listening(followUp = followUp, previous = if (followUp) lastAnswer else "", quiet = silent)
        AppLog.event("assistant: listening" + listOfNotNull("follow-up".takeIf { followUp }, "quiet".takeIf { quiet }, "restart".takeIf { restart }, "convo".takeIf { convo }).joinToString(", ", " (", ")").takeIf { followUp || quiet || restart || convo }.orEmpty())
        if (quiet || restart || panel) muteBeep()
        if (followUp && !restart) {
            heardInSession = false; wakeSession = false; windowUntil = System.currentTimeMillis() + FOLLOW_MS
            main.removeCallbacks(followTimeout); main.postDelayed(followTimeout, FOLLOW_MS); muteBeep()
        }
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
    }

    /** Soft "I'm listening" tick after Hey Drive (before the recognizer starts and the beep is muted). */
    private fun wakeTick() {
        try {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 45)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 120)
            main.postDelayed({ try { tg.release() } catch (_: Exception) {} }, 400)
        } catch (_: Exception) {}
    }

    /** The recognizer's start tone: silent for follow-ups and quiet restarts (the panel shows it is listening). */
    private fun muteBeep() = BeepMute.mute(app)

    private fun best(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()

    /** Ask a typed or heard question. */
    fun ask(question: String) {
        job?.cancel()
        LocalCommands.parse(question)?.let { runLocal(question, it); return }
        if (!hasKey) {
            AppLog.event("assistant: not an on-phone command: \"$question\"")
            convo = false
            _state.value = State.Error("I don't know that command. Try \"show the tires\", \"switch to metric\" or \"mark this moment\".", question)
            return
        }
        _state.value = State.Thinking(question)
        job = app.scope.launch {
            val t0 = System.currentTimeMillis()
            if (app.settings.value.liveVoice && askLive(question, t0)) return@launch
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
                convo = false
                _state.value = State.Error(msg, question)
            }
        }
    }

    /** Live answer playing (or being received). */
    private var liveSpeaking = false

    private fun stopLive() {
        player.stop()
        if (liveSpeaking) { liveSpeaking = false; _speaking.value = false }
    }

    /**
     * Gemini Live: the answer is spoken in Gemini's voice as it streams in. Returns false when Live
     * can't answer (no model, quota, network) so the old way (REST + the phone's voice) is used.
     */
    private suspend fun askLive(question: String, t0: Long): Boolean {
        var done = false
        var heard = false
        try {
            player.begin()
            val reply = live.ask(question, snapshot()) { pcm ->
                if (!heard) {
                    heard = true
                    main.post { liveSpeaking = true; _speaking.value = true }
                    val ms = System.currentTimeMillis() - t0
                    AppLog.event("assistant live: first audio after $ms ms")
                    if (_state.value is State.Thinking) _state.value = State.Answer(question, "…", "${prettyModel(live.modelName ?: "")} · ${"%.1f".format(Locale.US, ms / 1000.0)} s")
                }
                player.write(pcm)
            }
            done = true
            val ms = System.currentTimeMillis() - t0
            AppLog.event("assistant (${reply.model}, $ms ms, ${reply.audioBytes / 48} ms of audio${if (reply.tools.isNotEmpty()) ", tools ${reply.tools}" else ""}): \"$question\" -> \"${reply.text}\"")
            val text = reply.text.ifEmpty { if (reply.tools.isNotEmpty()) "Done." else "…" }
            val via = (_state.value as? State.Answer)?.via ?: "${prettyModel(reply.model)} · ${"%.1f".format(Locale.US, ms / 1000.0)} s"
            _state.value = State.Answer(question, text, via)
            if (!heard) { withContext(Dispatchers.Main) { speak(text) }; return true }   // tool-only turn: the phone says "Done."
            player.finish { main.post { if (liveSpeaking) { liveSpeaking = false; _speaking.value = false; afterSpeech() } } }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.event("assistant live failed (${e.message}), answering the old way")
            player.stop()
            if (heard) { withContext(Dispatchers.Main) { liveSpeaking = false; _speaking.value = false } }
            _state.value = State.Thinking(question)
            return false
        } finally {
            // Cut off mid-answer (mic tapped, closed): the session may still be sending this turn.
            if (!done) live.close()
        }
    }

    /** A simple command, done on the phone right away (no network). */
    private fun runLocal(question: String, c: LocalCommands.Command) {
        val t0 = System.currentTimeMillis()
        if (c.tool == "mark_moment") app.maneuvers.mark()   // first, before anything else
        job = app.scope.launch(Dispatchers.Main.immediate) {
            try {
                val res = if (c.tool != "mark_moment") runTool(c.tool, JSONObject(c.args as Map<*, *>)) else null
                val reply = res?.optString("final")?.takeIf { it.isNotEmpty() } ?: c.reply
                val ms = System.currentTimeMillis() - t0
                AppLog.event("assistant (on phone, $ms ms): \"$question\" -> ${c.tool} ${c.args}")
                _state.value = State.Answer(question, reply, "On phone · ${"%.1f".format(Locale.US, ms / 1000.0)} s", local = true)
                speak(reply)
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
        app.averageSpeed.describe(app.settings.value.units)?.let { extra += it }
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
        extra += sceneLines(st.units.imperial)
        app.sceneWatcher.describe()?.let { extra += it }
        extra += "Camera to Gemini (camera_look, watch_for): ${onOff(st.cameraToGemini)}"
        app.driverCam.state.value?.takeIf { System.currentTimeMillis() - it.timeMs < 3_000 }?.let { d ->
            extra += "Driver (cabin camera): ${d.attention.label}" +
                (d.kss?.let { ", estimated sleepiness %.1f on the Karolinska scale (1-10)".format(Locale.US, it) } ?: "") +
                ", yawns in 15 min ${d.yawns15Min}" +
                (d.perclos?.let { ", eyes closed %.0f%% of the last minute".format(Locale.US, it * 100) } ?: "") +
                (d.blinksPerMin?.let { ", %.0f blinks/min".format(Locale.US, it) } ?: "") +
                ", longest look away in 30 s %.1f s, microsleeps in 5 min ${d.microsleeps5Min}".format(Locale.US, d.longestGlance30S)
        }
        extra += "Phone time: ${SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())}"
        return VehicleSnapshot.describe(app.store.state.value, st.units, extra = extra)
    }

    /** The phone detector's view of the road in one line (context for camera questions). */
    fun sceneSummary(): String = sceneLines(app.settings.value.units.imperial).joinToString("; ")

    /** What the Camera page sees (vehicles, people, signs, distances, lane), for questions about the road. */
    private fun sceneLines(imperial: Boolean): List<String> {
        val f = app.vision.frame.value
            ?: return listOf("Camera: not running now (the road camera runs while the Camera page is open, and during trips when the Road camera setting is on).")
        val w = f.image.width.toFloat().coerceAtLeast(1f)
        val objs = f.vehicles.filter { it.hits >= 2 }.map { v ->
            val x = (v.box.left + v.box.right) / 2 / w
            val c = f.cutIns[v.id]
            com.dreyev.vlink.obd.SceneDescriber.Obj(v.box.label, v.group, v.distanceM, v.ttcS, x, f.inLane(v), c?.enterS, if (c != null) (if (x < 0.5f) "left" else "right") else null)
        }
        val lanes = f.lanes
        return com.dreyev.vlink.obd.SceneDescriber.describe(objs, lanes?.offsetM, lanes?.left != null && lanes.right != null,
            System.currentTimeMillis() - f.timeMs, imperial, f.fps)
    }

    /** "gemini-3.5-flash-lite" -> "3.5 Flash Lite"; "gemini-4-live" -> "4 Live". */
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
            "average_speed" -> {
                when (args.optString("action")) {
                    "start" -> app.averageSpeed.start()
                    "stop" -> app.averageSpeed.stop(speak = false)?.let { return ok.put("final", it) }
                    else -> {}
                }
                return ok.put("status", app.averageSpeed.describe(app.settings.value.units) ?: "not running")
            }
            "camera_look" -> return app.sceneWatcher.ask(args)
            "watch_for" -> return withContext(Dispatchers.Main) { app.sceneWatcher.watch(args) }
            "stop_watching" -> return withContext(Dispatchers.Main) { app.sceneWatcher.stop(args) }
            "trip_recording" -> {
                val start = args.optString("action") == "start"
                val running = app.trips.recordingFile.value != null
                if (start != running) app.trips.toggle()
                return ok.put("recording", start).put("already", start == running)
            }
            else -> throw IllegalArgumentException("Unknown tool $name")
        }
    }

    /** POST to Gemini with this app's key restrictions headers (also used for camera pictures). */
    suspend fun postJson(url: String, body: String, headers: Map<String, String>): Pair<Int, String> = post(url, body, headers)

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
                override fun onDone(id: String?) { _speaking.value = false; main.post { afterSpeech() } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { _speaking.value = false; main.post { afterSpeech() } }
                override fun onStop(id: String?, interrupted: Boolean) { _speaking.value = false }
            })
            pendingSpeech?.let { pendingSpeech = null; speak(it) }
        }
    }

    /** Say something on the app's own initiative (e.g. the average speed warning). Main thread. */
    fun announce(text: String) {
        // Don't talk over the driver or an answer.
        if (_state.value is State.Listening || _state.value is State.Thinking || _speaking.value) return
        warmUpTts()
        speak(text)
    }

    private fun speak(text: String) {
        val t = tts ?: run { main.post { afterSpeech() }; return }
        if (!ttsReady) { pendingSpeech = text; return }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer")
    }

    companion object {
        /** How long a "Hey Drive" conversation waits for the next command before going quiet. */
        const val FOLLOW_MS = 10_000L
        /** SpeechRecognizer.ERROR_SERVER_DISCONNECTED (API 31). */
        private const val ERROR_SERVER_DISCONNECTED = 11
        /** After "Hey Drive": how long the assistant keeps listening for the first command. */
        const val WAKE_WINDOW_MS = 10_000L
    }
}
