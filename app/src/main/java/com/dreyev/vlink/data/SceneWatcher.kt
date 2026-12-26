package com.dreyev.vlink.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.dreyev.vlink.BuildConfig
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.GeminiAssistant
import com.dreyev.vlink.obd.GeminiVision
import com.dreyev.vlink.obd.ManeuverEvent
import com.dreyev.vlink.obd.SceneWatch
import com.dreyev.vlink.obd.TripTracker
import com.dreyev.vlink.obd.WatchCamera
import com.dreyev.vlink.obd.WatchHit
import com.dreyev.vlink.obd.WatchTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Hey Drive's eyes: questions about what a camera sees ([ask]) and watch tasks ([watch]):
 * "tell me when you see a large blue building on the right".
 *
 * Pictures come from the cameras that are already running (road camera during a trip or with the
 * Camera page open; cabin camera when it is on): a small in-memory buffer keeps one JPEG per
 * second for the last [KEEP_MS], for "what was that sign we just passed?". (The event-clip buffer
 * is video on disk, and the segment being recorded can't be read until it closes.)
 *
 * Watches for objects the phone's detector knows run on the phone; the rest send one picture every
 * [SceneWatch.INTERVAL_MS] to a fast Gemini model, all tasks of a camera in one request. A match
 * plays a tone, says a few words, shows a banner (phone and car) and goes into the events list
 * with a photo of the match.
 */
class SceneWatcher(private val app: VLinkApp, private val scope: CoroutineScope) {
    private class Shot(val t: Long, val jpeg: ByteArray)

    private val rings = mapOf(WatchCamera.ROAD to ArrayDeque<Shot>(), WatchCamera.CABIN to ArrayDeque<Shot>())
    val watch = SceneWatch()
    private val vision = GeminiVision(BuildConfig.GEMINI_API_KEY, { u, b, h -> app.assistant.postJson(u, b, h) })

    private val _tasks = MutableStateFlow<List<WatchTask>>(emptyList())
    val tasks: StateFlow<List<WatchTask>> = _tasks

    /** A match on show (banner on the phone and the car screen). */
    class Shown(val hit: WatchHit, val photo: Bitmap?, val timeMs: Long)
    private val _shown = MutableStateFlow<Shown?>(null)
    val shown: StateFlow<Shown?> = _shown
    fun dismiss() { _shown.value = null }

    private val _paused = MutableStateFlow(false)
    /** The trip ended and the driver hasn't said yet whether to go on: nothing is checked or sent. */
    val paused: StateFlow<Boolean> = _paused
    fun pause() {
        _paused.value = true
        rings.values.forEach { r -> synchronized(r) { r.clear() } }   // no pictures kept after the trip
    }
    fun resume() { _paused.value = false; if (watch.tasks.isNotEmpty()) start() }

    private var loop: Job? = null
    /** Detector track ids already reported, per "every" task (the same truck isn't reported twice). */
    private val seenTracks = java.util.concurrent.ConcurrentHashMap<Int, MutableSet<Int>>()

    init {
        app.vision.frameTap = { bmp -> keep(WatchCamera.ROAD, bmp) }
        app.driverCam.frameTap = { bmp -> keep(WatchCamera.CABIN, bmp) }
    }

    private fun keep(cam: WatchCamera, bmp: Bitmap) {
        val ring = rings.getValue(cam)
        val now = System.currentTimeMillis()
        synchronized(ring) { if (ring.isNotEmpty() && now - ring.last().t < STEP_MS) return }
        val scale = MAX_PX.toFloat() / maxOf(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val out = java.io.ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 75, out)
        if (small !== bmp) small.recycle()
        synchronized(ring) {
            ring.addLast(Shot(now, out.toByteArray()))
            while (ring.isNotEmpty() && now - ring.first().t > KEEP_MS) ring.removeFirst()
        }
    }

    /** The newest picture, if it's fresh (the camera is running). */
    private fun latest(cam: WatchCamera): Shot? {
        val ring = rings.getValue(cam)
        return synchronized(ring) { ring.lastOrNull()?.takeIf { System.currentTimeMillis() - it.t < FRESH_MS } }
    }

    /** Why [cam] can't be used now, or null when it can. */
    private fun cameraProblem(cam: WatchCamera): String? = when {
        latest(cam) != null -> null
        cam == WatchCamera.ROAD -> "The road camera isn't running. It runs during a trip (with the Road camera setting on) or while the Camera page is open."
        !app.settings.value.cabinCamera -> "The cabin camera is off. Turn on Cabin camera in Settings."
        else -> "The cabin camera isn't running right now. It runs during a trip or while the Camera page is open."
    }

    private val geminiOff = "Camera to Gemini is off in Settings, so I can't send camera pictures to Gemini."

    // ---- Questions -------------------------------------------------------------------------------

    /** Tool camera_look: the answer to speak. */
    suspend fun ask(args: JSONObject): JSONObject {
        val cam = if (args.optString("camera") == "cabin") WatchCamera.CABIN else WatchCamera.ROAD
        val question = args.optString("question").ifBlank { "What do you see?" }
        if (!app.settings.value.cameraToGemini) return JSONObject().put("error", geminiOff)
        cameraProblem(cam)?.let { return JSONObject().put("error", it) }
        val back = args.optDouble("seconds_ago", 0.0).takeIf { !it.isNaN() }?.coerceIn(0.0, KEEP_MS / 1000.0) ?: 0.0
        val now = System.currentTimeMillis()
        val ring = rings.getValue(cam)
        // Now: the newest picture. Looking back: 4 pictures spread over the asked span, up to now.
        val shots = synchronized(ring) {
            if (back < 1.0) listOfNotNull(ring.lastOrNull())
            else {
                val from = now - ((back + 2) * 1000).toLong()
                val span = ring.filter { it.t >= from }
                if (span.size <= 4) span else List(4) { i -> span[(i * (span.size - 1)) / 3] }
            }
        }
        val frames = shots.map { GeminiVision.Frame(it.jpeg, (now - it.t) / 1000.0) }
        val ctx = if (cam == WatchCamera.ROAD) app.assistant.sceneSummary() else ""
        val t0 = System.currentTimeMillis()
        return try {
            val answer = vision.ask(question, frames, cam == WatchCamera.CABIN, ctx)
            AppLog.event("camera look (${vision.modelName}, ${frames.size} pictures, ${System.currentTimeMillis() - t0} ms): \"$question\" -> \"$answer\"")
            JSONObject().put("answer", answer)
        } catch (e: GeminiAssistant.AssistantException) {
            AppLog.event("camera look failed: ${e.message}")
            JSONObject().put("error", e.message)
        }
    }

    // ---- Watch tasks -----------------------------------------------------------------------------

    /** Tool watch_for. */
    fun watch(args: JSONObject): JSONObject {
        val cam = if (args.optString("camera") == "cabin") WatchCamera.CABIN else WatchCamera.ROAD
        val what = args.optString("what")
        val local = cam == WatchCamera.ROAD && SceneWatch.localTarget(what) != null
        if (!local && !app.settings.value.cameraToGemini) return JSONObject().put("error", geminiOff)
        cameraProblem(cam)?.let { return JSONObject().put("error", it) }
        return when (val r = watch.add(what, args.optBoolean("every"), cam)) {
            is SceneWatch.Added.Refused -> JSONObject().put("error", r.why)
            is SceneWatch.Added.Ok -> {
                val t = r.task
                app.trip.newTask()
                publish()
                start()
                val delayS = SceneWatch.delayS(SceneWatch.INTERVAL_MS, vision.checkMs, t.local != null)
                val kmh = app.motion.speedKmh() ?: 0.0
                val imperial = app.settings.value.units.imperial
                val dist = delayS * kmh / 3.6
                val late = "Alerts may come about %.0f seconds late".format(Locale.US, delayS) +
                    (if (kmh >= 15) ", about %.0f %s at this speed".format(Locale.US, if (imperial) dist * 3.28084 else dist, if (imperial) "feet" else "meters") else "")
                AppLog.event("watch ${t.id}: \"${t.what}\" (${if (t.local != null) "on phone" else "Gemini"}, ${cam.name.lowercase()} camera${if (t.every) ", every match" else ""}), delay ~%.1f s".format(Locale.US, delayS))
                JSONObject().put("ok", true).put("watching", t.what).put("minutes", SceneWatch.DURATION_MS / 60_000)
                    .put("every_match", t.every).put("on_phone_only", t.local != null).put("delay_seconds", "%.0f".format(Locale.US, delayS))
                    .put("tell_driver", "$late.")
            }
        }
    }

    /** Tool stop_watching. */
    fun stop(args: JSONObject): JSONObject {
        val gone = watch.stop(args.optString("what"))
        gone.forEach { seenTracks.remove(it.id); AppLog.event("watch ${it.id}: stopped by the driver") }
        publish()
        val final = when {
            gone.isEmpty() -> "I wasn't watching for that."
            gone.size == 1 -> "Stopped watching for ${gone[0].what}."
            else -> "Stopped watching."
        }
        return JSONObject().put("ok", true).put("stopped", gone.size).put("final", final)
    }

    /** Ends every task without a word (trip over, app closed). */
    fun stopAll(why: String) {
        watch.stop(null).forEach { seenTracks.remove(it.id); AppLog.event("watch ${it.id}: closed ($why)") }
        _paused.value = false
        publish()
    }

    /** Tasks still within their time; the ones past it go without a word. */
    fun current(): List<WatchTask> {
        watch.expire().forEach { seenTracks.remove(it.id); AppLog.event("watch ${it.id}: time was up") }
        publish()
        return watch.tasks
    }

    /** "Watching" line for the assistant's snapshot. */
    fun describe(): String? {
        val now = System.currentTimeMillis()
        val ts = watch.tasks.takeIf { it.isNotEmpty() } ?: return null
        return "Watching (camera alerts): " + ts.joinToString("; ") {
            "${it.what} (${it.camera.name.lowercase()} camera, ${(it.untilMs - now + 59_999) / 60_000} min left${if (it.every) ", every match, ${it.matches} so far" else ""})"
        }
    }

    private fun publish() { _tasks.value = watch.tasks }

    private fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch(Dispatchers.Default) {
            var lastRemote = 0L
            while (isActive) {
                watch.expire().forEach { t ->
                    seenTracks.remove(t.id)
                    AppLog.event("watch ${t.id}: ended after ${SceneWatch.DURATION_MS / 60_000} min")
                    // Only to someone who is driving or looking: not from a parked car or a locked phone.
                    if (app.trip.phase.value == TripTracker.Phase.DRIVING || (app.visible.value && !_paused.value)) say("Stopped watching for ${t.what}.")
                }
                publish()
                if (watch.tasks.isEmpty()) break
                if (_paused.value) { delay(1_000); continue }
                checkLocal()
                val now = System.currentTimeMillis()
                if (now - lastRemote >= SceneWatch.INTERVAL_MS) {
                    lastRemote = now
                    for (cam in WatchCamera.entries) {
                        val ts = watch.remote(cam)
                        if (ts.isEmpty() || !app.settings.value.cameraToGemini) continue
                        val shot = latest(cam) ?: continue
                        val hits = try { vision.check(ts, shot.jpeg, cam == WatchCamera.CABIN) }
                            catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: Exception) { AppLog.event("watch check failed: ${e.message}"); delay(5_000); emptyList() }
                        for (h in hits) if (!_paused.value && watch.matched(h.task.id)) found(h, shot.jpeg, shot.t)
                    }
                }
                delay(250)
            }
        }
    }

    /** Watches the phone's detector can do: its tracked objects, no pictures sent. */
    private suspend fun checkLocal() {
        val ts = watch.local()
        if (ts.isEmpty()) return
        val f = app.vision.frame.value ?: return
        if (System.currentTimeMillis() - f.timeMs > FRESH_MS) return
        val w = f.image.width.toFloat().coerceAtLeast(1f); val h = f.image.height.toFloat().coerceAtLeast(1f)
        for (t in ts) {
            val target = t.local ?: continue
            val seen = seenTracks.getOrPut(t.id) { HashSet() }
            val v = f.vehicles.firstOrNull { it.hits >= 3 && it.id !in seen && target.matches(it.box.label, (it.box.left + it.box.right) / 2 / w) } ?: continue
            if (!watch.matched(t.id)) continue
            seen += v.id
            val cx = (v.box.left + v.box.right) / 2 / w
            val box = floatArrayOf(v.box.top / h, v.box.left / w, v.box.bottom / h, v.box.right / w)
            val shot = latest(WatchCamera.ROAD)
            found(WatchHit(t, SceneWatch.whereOf(cx) + (v.distanceM?.let { d -> ", about ${distText(d)}" } ?: ""), box, v.box.label), shot?.jpeg, shot?.t ?: System.currentTimeMillis())
        }
    }

    private fun distText(m: Float): String =
        if (app.settings.value.units.imperial) "%.0f feet".format(Locale.US, m * 3.28084f) else "%.0f meters".format(Locale.US, m)

    private suspend fun found(h: WatchHit, jpeg: ByteArray?, t: Long) {
        val text = SceneWatch.alertText(h)
        AppLog.event("watch ${h.task.id}: match \"${h.task.what}\" at ${h.where}" + (if (h.note.isNotBlank()) " (${h.note})" else "") +
            ", picture ${(System.currentTimeMillis() - t) / 1000.0} s old")
        val (bmp, file) = withContext(Dispatchers.IO) { photo(jpeg, h.box, t) }
        _shown.value = Shown(h, bmp, System.currentTimeMillis())
        withContext(Dispatchers.Main) { app.alerts.sighting(text) }
        val side = h.box?.let { b -> val cx = (b[1] + b[3]) / 2; if (cx < 0.4f) 1 else if (cx > 0.6f) -1 else 0 } ?: 0
        app.maneuvers.reportSighting(ManeuverEvent.sighting(t, app.motion.speedKmh() ?: 0.0, side, h.task.what, file?.absolutePath))
        scope.launch { delay(BANNER_MS); if (_shown.value?.hit === h) _shown.value = null }
    }

    /** The match picture with its box drawn, saved for the events list. */
    private fun photo(jpeg: ByteArray?, box: FloatArray?, t: Long): Pair<Bitmap?, File?> {
        jpeg ?: return null to null
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null to null
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true); src.recycle()
        if (box != null) {
            val c = android.graphics.Canvas(bmp)
            val p = android.graphics.Paint().apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = bmp.width / 160f + 2f; color = 0xFF39C5FF.toInt(); isAntiAlias = true }
            c.drawRect(box[1] * bmp.width, box[0] * bmp.height, box[3] * bmp.width, box[2] * bmp.height, p)
        }
        val dir = File(app.filesDir, "sightings").apply { mkdirs() }
        // Keep the newest 100.
        dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(99)?.forEach { it.delete() }
        val f = File(dir, "seen-%tY%<tm%<td-%<tH%<tM%<tS.jpg".format(java.util.Date(t)))
        return try { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }; bmp to f }
        catch (e: Exception) { AppLog.error("watch: photo not saved", e); bmp to null }
    }

    private suspend fun say(text: String) = withContext(Dispatchers.Main) { app.assistant.announce(text) }

    companion object {
        const val KEEP_MS = 12_000L
        const val STEP_MS = 1_000L
        const val FRESH_MS = 3_000L
        const val MAX_PX = 768
        const val BANNER_MS = 8_000L
    }
}
