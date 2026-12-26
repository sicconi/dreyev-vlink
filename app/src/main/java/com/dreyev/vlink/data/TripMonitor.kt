package com.dreyev.vlink.data

import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.TripTracker
import com.dreyev.vlink.obd.WatchCamera
import com.dreyev.vlink.service.TripEndNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One place that knows whether a trip is on ([TripTracker]). When it ends the trip cameras stop at
 * once, and anything the driver had asked for and left running (watches, the trip log, the average
 * speed check) is put to them once: keep going, or close. No answer in [ANSWER_MS] closes them
 * (Roberto, Dec 2026: a watch was still running after he had parked and taken the phone away).
 * All on the main thread.
 */
class TripMonitor(private val app: VLinkApp, private val scope: CoroutineScope) {
    /** The open question: what is still running, in words. */
    data class Question(val items: List<String>, val untilMs: Long)

    /** What the camera service needs to know. */
    data class Cameras(val trip: Boolean, val paused: Boolean, val keepRoad: Boolean, val keepCabin: Boolean)

    private val tracker = TripTracker()
    private val _phase = MutableStateFlow(TripTracker.Phase.IDLE)
    val phase: StateFlow<TripTracker.Phase> = _phase
    private val _question = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = _question
    /** The driver chose to keep watching after the trip: the cameras those watches need stay on until they end. */
    private val keep = MutableStateFlow(false)
    private val _parked = MutableStateFlow(false)
    /** The trip ended and the app hasn't been opened again since: the screen may go off. */
    val parked: StateFlow<Boolean> = _parked

    val cameras: Flow<Cameras> = combine(_phase, keep, app.sceneWatcher.tasks) { p, k, tasks ->
        Cameras(
            p == TripTracker.Phase.DRIVING, p == TripTracker.Phase.PAUSED,
            k && tasks.any { it.camera == WatchCamera.ROAD }, k && tasks.any { it.camera == WatchCamera.CABIN },
        )
    }.distinctUntilChanged()

    init {
        scope.launch(Dispatchers.Main) {
            while (isActive) {
                try { step(System.currentTimeMillis()) } catch (e: Exception) { AppLog.error("trip", e) }
                delay(if (_phase.value == TripTracker.Phase.IDLE && _question.value == null) 2_000 else 1_000)
            }
        }
        scope.launch(Dispatchers.Main) { app.visible.collect { if (it) _parked.value = false } }
    }

    private fun step(now: Long) {
        val before = tracker.phase
        val end = tracker.update(app.store.state.value, now)
        _phase.value = tracker.phase
        if (tracker.phase != before) AppLog.event("trip: ${before.name.lowercase()} -> ${tracker.phase.name.lowercase()}" + (end?.let { " (${it.why})" } ?: ""))
        if (end != null) ended(end, now)
        else if (tracker.phase == TripTracker.Phase.DRIVING && before == TripTracker.Phase.IDLE) started()
        _question.value?.let { if (now >= it.untilMs) { AppLog.event("trip: no answer, closing"); close("no answer after the trip") } }
        if (keep.value && app.sceneWatcher.tasks.value.isEmpty()) keep.value = false
    }

    private fun started() {
        _parked.value = false
        keep.value = false
        // Drove on (a short stop, a dropped link) before answering: everything just goes on.
        if (_question.value != null) { AppLog.event("trip: driving again, requested tasks go on"); dropQuestion() }
        app.sceneWatcher.resume()
    }

    private fun ended(end: TripTracker.End, now: Long) {
        _parked.value = true
        keep.value = false
        app.sceneWatcher.pause()
        val watches = app.sceneWatcher.current()
        val items = watches.map { "Watching for ${it.what}" } +
            listOfNotNull("Trip log recording".takeIf { app.trips.recordingFile.value != null }, "Average speed check".takeIf { app.averageSpeed.running })
        if (items.isEmpty()) { app.sceneWatcher.resume(); return }
        val q = Question(items, now + ANSWER_MS)
        _question.value = q
        AppLog.event("trip: asking about ${items.joinToString("; ")}")
        TripEndNotice.show(app, q)
        // Out loud only when the car was switched off just now: the driver is still there to hear it.
        // Otherwise they may have left with the phone, so the notification has to do.
        if (end.certain) app.assistant.announce("Trip ended. " + (if (watches.isNotEmpty()) "I paused watching for ${watches.joinToString(" and ") { it.what }}. " else "") + "Keep going or close? Choose on the phone.")
    }

    /** "Keep going". */
    fun keepGoing() {
        if (_question.value == null) return
        AppLog.event("trip: driver keeps the requested tasks")
        dropQuestion()
        keep.value = app.sceneWatcher.current().isNotEmpty()
        app.sceneWatcher.resume()
    }

    /** "Close them". */
    fun close(why: String = "closed by the driver") {
        dropQuestion()
        keep.value = false
        app.sceneWatcher.stopAll(why)
        if (app.trips.recordingFile.value != null) { app.trips.stop(); AppLog.event("trip log: closed ($why)") }
        if (app.averageSpeed.running) app.averageSpeed.stop(speak = false)
    }

    /** "Close app": no question, no watches. */
    fun closeAll(why: String) { dropQuestion(); keep.value = false; app.sceneWatcher.stopAll(why) }

    /** The driver just asked for a new watch while the question was open: they are clearly still at it. */
    fun newTask() { if (_question.value != null) keepGoing() }

    fun leftVehicle() { scope.launch(Dispatchers.Main) { tracker.leftVehicle(System.currentTimeMillis()) } }

    private fun dropQuestion() { _question.value = null; TripEndNotice.cancel(app) }

    companion object { const val ANSWER_MS = 2 * 60_000L }
}
