package com.dreyev.vlink.data

import android.content.Context
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.SectionAverage
import com.dreyev.vlink.obd.UnitPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Average speed over a stretch of highway with section ("average speed") cameras: Start at the
 * entrance, Stop at the exit. Twice a second it adds the speed (GPS when fresh, else the car's),
 * publishes the running average against limit + margin, and says it out loud when the average
 * goes over. Survives an app restart (a stretch can be long).
 */
class AverageSpeedMonitor(private val app: VLinkApp, scope: CoroutineScope) {
    private val prefs = app.getSharedPreferences("section_avg", Context.MODE_PRIVATE)
    private val avg = SectionAverage()
    private val _status = MutableStateFlow<SectionAverage.Status?>(null)
    /** Null = never started (or cleared); running = false after Stop holds the final numbers. */
    val status: StateFlow<SectionAverage.Status?> = _status
    private var lastLevel = SectionAverage.Level.OK
    private var lastSpokenOver = 0L
    private var lastSave = 0L

    init {
        val start = prefs.getLong("start", -1)
        if (start > 0 && System.currentTimeMillis() - start < 6 * 3_600_000L) {
            avg.restore(start, prefs.getFloat("km", 0f).toDouble(), prefs.getLong("last_t", start), prefs.getFloat("last_kmh", 0f).toDouble())
            AppLog.event("average speed: resumed section started ${(System.currentTimeMillis() - start) / 60_000} min ago")
        }
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                try { tick(System.currentTimeMillis()) } catch (e: Exception) { AppLog.error("average speed", e) }
                delay(500)
            }
        }
    }

    private fun speedNow(now: Long): Double? {
        val s = app.store.state.value
        s.gps?.takeIf { now - it.timeMs < 3_000 }?.value?.speedKmh?.let { return it }
        return s.speedKmh?.takeIf { now - it.timeMs < 3_000 }?.value
    }

    private fun limits() = app.settings.value.let { it.avgLimitKmh to it.avgMarginKmh }

    private fun tick(now: Long) {
        if (!avg.running) return
        avg.add(now, speedNow(now))
        val (limit, margin) = limits()
        val st = avg.status(now, limit, margin)
        _status.value = st
        if (now - lastSave > 5_000) { save(); lastSave = now }
        val u = app.settings.value.units
        // Say it when the average goes over, and again every 2 minutes while it stays over.
        if (st.level == SectionAverage.Level.OVER && (lastLevel != SectionAverage.Level.OVER || now - lastSpokenOver > 120_000)) {
            lastSpokenOver = now
            val keep = st.recoverKmh?.let { " Keep under ${speed(u, it)} for the next ${if (u.imperial) "5 miles" else "8 kilometers"}." } ?: " Slow down."
            say("Average speed ${speed(u, st.avgKmh!!)}, over the limit.$keep")
        } else if (st.level == SectionAverage.Level.CLOSE && lastLevel == SectionAverage.Level.OK) {
            say("Average speed ${speed(u, st.avgKmh!!)}, close to the limit.")
        }
        lastLevel = st.level
    }

    private fun speed(u: UnitPrefs, kmh: Double) = "%.0f %s".format(Locale.US, u.speed(kmh), if (u.imperial) "miles per hour" else "kilometers per hour")

    private fun say(text: String) {
        AppLog.event("average speed: \"$text\"")
        app.scope.launch(Dispatchers.Main) { app.assistant.announce(text) }
    }

    fun start() {
        val now = System.currentTimeMillis()
        avg.start(now, speedNow(now) ?: 0.0)
        lastLevel = SectionAverage.Level.OK; lastSpokenOver = 0L
        val (limit, margin) = limits()
        _status.value = avg.status(now, limit, margin)
        save()
        AppLog.event("average speed: started (limit %.0f + %.0f km/h)".format(Locale.US, limit, margin))
    }

    /** Ends the section; returns (and with [speak], says) the final average. */
    fun stop(speak: Boolean = true): String? {
        if (!avg.running) return null
        val now = System.currentTimeMillis()
        avg.stop(now)
        val (limit, margin) = limits()
        val st = avg.status(now, limit, margin)
        _status.value = st
        prefs.edit().remove("start").apply()
        val u = app.settings.value.units
        val dist = if (u.imperial) "%.1f miles".format(Locale.US, st.distanceKm / 1.609344) else "%.1f kilometers".format(Locale.US, st.distanceKm)
        AppLog.event("average speed: stopped, %.1f km in %.0f s, avg %s".format(Locale.US, st.distanceKm, st.elapsedS, st.avgKmh?.let { "%.1f km/h".format(Locale.US, it) } ?: "-"))
        val text = st.avgKmh?.let { "Final average ${speed(u, it)} over $dist" + if (st.level == SectionAverage.Level.OVER) ", over the limit." else "." }
        if (speak && text != null) say(text)
        return text
    }

    /** Hide the final result. */
    fun clear() { if (!avg.running) { avg.clear(); _status.value = null } }

    val running get() = avg.running

    private fun save() {
        prefs.edit().putLong("start", avg.startMs).putFloat("km", avg.distanceKm.toFloat())
            .putLong("last_t", avg.lastSampleMs).putFloat("last_kmh", avg.lastSpeedKmh.toFloat()).apply()
    }

    /** One line for the voice assistant's picture of the car. */
    fun describe(u: UnitPrefs): String? {
        val st = _status.value ?: return null
        val a = st.avgKmh?.let { UnitPrefs.fmt(u.speed(it), 1) + " " + u.speedUnit } ?: "not enough data yet"
        val lim = UnitPrefs.fmt(u.speed(st.thresholdKmh), 0) + " " + u.speedUnit
        return (if (st.running) "Average speed check running: " else "Average speed check finished: ") +
            "average $a over ${UnitPrefs.fmt(if (u.imperial) st.distanceKm / 1.609344 else st.distanceKm, 1)} ${if (u.imperial) "mi" else "km"}, " +
            "ticket above $lim (limit + margin), " + if (st.aheadS > 0) "%.0f s too fast".format(Locale.US, st.aheadS) else "%.0f s to spare".format(Locale.US, -st.aheadS)
    }
}
