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
    /** Limit in force for the running section (km/h): from the map per stretch, else the user's. */
    private var sectionLimit = 0.0
    /** The user set the limit with -/+ since the last section: don't take it from the map at Start. */
    private var manualOverride = false
    private val _limit = MutableStateFlow(Pair(app.settings.value.avgLimitKmh, false))
    /** Limit to show on the card (km/h) and whether it comes from the map. */
    val limit: StateFlow<Pair<Double, Boolean>> = _limit

    init {
        val start = prefs.getLong("start", -1)
        if (start > 0 && System.currentTimeMillis() - start < 6 * 3_600_000L) {
            avg.restore(
                start, prefs.getFloat("km", 0f).toDouble(), prefs.getLong("last_t", start), prefs.getFloat("last_kmh", 0f).toDouble(),
                prefs.getFloat("legal_h", 0f).toDouble(), prefs.getBoolean("per_segment", false),
            )
            sectionLimit = prefs.getFloat("section_limit", 0f).toDouble().takeIf { it > 0 } ?: app.settings.value.avgLimitKmh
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

    /** The map's limit for the road now (null = feature off, no GPS, or no limit on the map here). */
    private fun mapLimit(now: Long): Double? {
        if (!app.settings.value.speedLimits) return null
        return app.store.state.value.speedLimit?.takeIf { now - it.timeMs < 5_000 }?.value?.kmh
    }

    private fun limits() = (if (avg.running) sectionLimit else app.settings.value.avgLimitKmh) to app.settings.value.avgMarginKmh

    private fun tick(now: Long) {
        val map = mapLimit(now)
        if (!avg.running) {
            _limit.value = if (map != null && !manualOverride) map to true else app.settings.value.avgLimitKmh to false
            return
        }
        if (avg.perSegment && map != null && map != sectionLimit) {
            AppLog.event("average speed: limit now %.0f km/h (map)".format(Locale.US, map))
            sectionLimit = map
        }
        val (limit, margin) = limits()
        _limit.value = limit to avg.perSegment
        avg.add(now, speedNow(now), limit + margin)
        val st = avg.status(now, limit, margin)
        _status.value = st
        if (now - lastSave > 5_000) { save(); lastSave = now }
        // Sound when the average goes over (again every 2 minutes while it stays over), or gets close.
        if (st.level == SectionAverage.Level.OVER && (lastLevel != SectionAverage.Level.OVER || now - lastSpokenOver > 120_000)) {
            lastSpokenOver = now
            app.alerts.speed(AudioAlerts.Kind.SPEED_OVER)
        } else if (st.level == SectionAverage.Level.CLOSE && lastLevel == SectionAverage.Level.OK) {
            app.alerts.speed(AudioAlerts.Kind.SPEED_CLOSE)
        }
        lastLevel = st.level
    }

    private fun speed(u: UnitPrefs, kmh: Double) = "%.0f %s".format(Locale.US, u.speed(kmh), if (u.imperial) "miles per hour" else "kilometers per hour")

    private fun say(text: String) {
        AppLog.event("average speed: \"$text\"")
        app.alerts.say(text)
    }

    fun start() {
        val now = System.currentTimeMillis()
        avg.start(now, speedNow(now) ?: 0.0)
        val map = mapLimit(now)?.takeIf { !manualOverride }
        avg.perSegment = map != null
        sectionLimit = map ?: app.settings.value.avgLimitKmh
        _limit.value = sectionLimit to avg.perSegment
        lastLevel = SectionAverage.Level.OK; lastSpokenOver = 0L
        val (limit, margin) = limits()
        _status.value = avg.status(now, limit, margin)
        save()
        AppLog.event("average speed: started (limit %.0f + %.0f km/h, %s)".format(Locale.US, limit, margin, if (avg.perSegment) "from the map" else "set by hand"))
    }

    /** Ends the section; returns (and with [speak], says) the final average. */
    fun stop(speak: Boolean = true): String? {
        if (!avg.running) return null
        val now = System.currentTimeMillis()
        val (limit, margin) = limits()
        avg.stop(now, limit + margin)
        manualOverride = false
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
    fun clear() { if (!avg.running) { avg.clear(); _status.value = null; manualOverride = false } }

    /**
     * The user set the limit with -/+ on the card: it replaces the map's for this section (or the
     * next one), and becomes the default.
     */
    fun setLimit(kmh: Double) {
        val v = kmh.coerceIn(20.0, 200.0)
        if (avg.running) {
            if (avg.perSegment) AppLog.event("average speed: limit set by hand, map limits off for this section")
            avg.perSegment = false
            sectionLimit = v
        } else manualOverride = true
        _limit.value = v to false
    }

    val running get() = avg.running

    private fun save() {
        prefs.edit().putLong("start", avg.startMs).putFloat("km", avg.distanceKm.toFloat())
            .putLong("last_t", avg.lastSampleMs).putFloat("last_kmh", avg.lastSpeedKmh.toFloat())
            .putFloat("legal_h", avg.legalH.toFloat()).putBoolean("per_segment", avg.perSegment).putFloat("section_limit", sectionLimit.toFloat()).apply()
    }

    /** One line for the voice assistant's picture of the car. */
    fun describe(u: UnitPrefs): String? {
        val st = _status.value ?: return null
        val a = st.avgKmh?.let { UnitPrefs.fmt(u.speed(it), 1) + " " + u.speedUnit } ?: "not enough data yet"
        val lim = UnitPrefs.fmt(u.speed(st.thresholdKmh), 0) + " " + u.speedUnit
        return (if (st.running) "Average speed check running: " else "Average speed check finished: ") +
            "average $a over ${UnitPrefs.fmt(if (u.imperial) st.distanceKm / 1.609344 else st.distanceKm, 1)} ${if (u.imperial) "mi" else "km"}, " +
            "ticket above $lim (limit + margin${if (st.fromMap) ", limits from the map" else ""}), " + if (st.aheadS > 0) "%.0f s too fast".format(Locale.US, st.aheadS) else "%.0f s to spare".format(Locale.US, -st.aheadS)
    }
}
