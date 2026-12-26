package com.dreyev.vlink.data

import android.content.Context
import com.dreyev.vlink.obd.EfficiencyTotals
import com.dreyev.vlink.obd.EfficiencyTracker
import com.dreyev.vlink.obd.LinkState
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.VehicleStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Samples speed and battery power (or fuel rate) four times a second and publishes instant,
 * trip and long-term efficiency into the vehicle state. Long-term totals survive restarts.
 * The trip ends when the car is switched off (READY gone for 5 s), at a charging stop of a minute
 * or more, or after 10 minutes standing still or without data; the next one starts when the car moves.
 */
class EfficiencyMonitor(context: Context, private val store: VehicleStore, scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("efficiency", Context.MODE_PRIVATE)
    private val ev = EfficiencyTracker(load("ev"))
    private val fuel = EfficiencyTracker(load("fuel"))
    private var lastActive = 0L
    private var lastSave = 0L
    private var stillSince = 0L
    private var chargingSince = 0L
    private var newTripPending = false
    private var offSince = 0L

    init {
        scope.launch {
            while (isActive) {
                try { tick(System.currentTimeMillis()) } catch (e: Exception) { AppLog.error("efficiency", e) }
                delay(250)
            }
        }
    }

    private fun tick(now: Long) {
        val s = store.state.value
        if (s.link.state != LinkState.CONNECTED) return
        // Car switched off (READY gone for a few seconds): this trip is over; the next starts when it moves.
        val off = s.engine?.takeIf { now - it.timeMs < 10_000 }?.value == com.dreyev.vlink.obd.EngineState.OFF
        if (off) { if (offSince == 0L) offSince = now; if (now - offSince > OFF_ENDS_TRIP_MS) newTripPending = true } else offSince = 0L
        val electric = s.isEv
        val rateReading = if (electric) s.hvPowerKw else s.fuelRateLph
        val rate = rateReading?.takeIf { now - it.timeMs < 5_000 }?.value ?: return
        val speed = s.speedKmh?.takeIf { now - it.timeMs < 5_000 }?.value
            ?: s.gps?.value?.speedKmh ?: return
        val tracker = if (electric) ev else fuel
        if (lastActive != 0L && now - lastActive > NEW_TRIP_AFTER_MS) newTripPending = true
        lastActive = now
        val still = speed < 1.0
        if (!still) {
            stillSince = 0L
            if (newTripPending) { tracker.resetTrip(); newTripPending = false; AppLog.event("efficiency: new trip") }
        } else {
            if (stillSince == 0L) stillSince = now
            val charging = electric && rate < -1.0
            if (charging && chargingSince == 0L) chargingSince = now
            if (!charging) chargingSince = 0L
            // The trip ends at a charging stop or a long stop; it restarts when the car moves again.
            if ((chargingSince != 0L && now - chargingSince > CHARGE_ENDS_TRIP_MS) || now - stillSince > NEW_TRIP_AFTER_MS) newTripPending = true
        }
        val e = tracker.add(now, speed, rate, electric, estimated = !electric && rateReading.source == Source.EST)
        store.update { it.copy(efficiency = e) }
        if (now - lastSave > 15_000) { save(); lastSave = now }
    }

    /** Current kind's trip back to zero (the long-term average keeps it). */
    fun resetTrip() {
        current().resetTrip(); refresh(); save()
    }

    /** Current kind's long-term average back to zero. */
    fun resetLongTerm() {
        current().resetLifetime(); refresh(); save()
    }

    fun save() {
        prefs.edit()
            .putFloat("ev_km", ev.lifetimeTotals.km.toFloat()).putFloat("ev_energy", ev.lifetimeTotals.energy.toFloat())
            .putFloat("fuel_km", fuel.lifetimeTotals.km.toFloat()).putFloat("fuel_energy", fuel.lifetimeTotals.energy.toFloat())
            .apply()
    }

    private fun current() = if (store.state.value.isEv) ev else fuel

    private fun refresh() {
        // Re-publish right away so the screen shows the reset without waiting for motion.
        store.update { s -> s.efficiency?.let { e -> s.copy(efficiency = e.copy(trip = null, tripKm = 0.0).let { x ->
            val life = current().lifetimeTotals
            x.copy(lifetimeKm = life.km, lifetime = if (life.km < 0.1 || life.energy <= 0) null else life.km / life.energy)
        }) } ?: s }
    }

    private fun load(kind: String): EfficiencyTotals {
        val t = EfficiencyTotals(prefs.getFloat("${kind}_km", 0f).toDouble(), prefs.getFloat("${kind}_energy", 0f).toDouble())
        // Totals from before the charging fix can hold negative energy (charging counted as regen): start over.
        return if (t.energy <= 0.0 && t.km > 0.0) EfficiencyTotals().also { AppLog.event("efficiency: $kind long-term totals were damaged by charging, reset") } else t
    }

    private companion object { const val NEW_TRIP_AFTER_MS = 10 * 60_000L; const val CHARGE_ENDS_TRIP_MS = 60_000L; const val OFF_ENDS_TRIP_MS = 5_000L }
}
