package com.dreyev.vlink.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import com.dreyev.vlink.data.AppLog
import com.dreyev.vlink.obd.GpsFix
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.VehicleStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Phone GNSS: position, GPS speed, heading, altitude and satellite count. */
@SuppressLint("MissingPermission")
class PhoneLocation(context: Context, private val store: VehicleStore) {
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var sats: Int? = null
    private var lastSpeed: Double? = null
    private var lastT = 0L
    private var running = false

    /**
     * Positions driven this session, for the map trace. A point is added once the car has moved
     * at least [MIN_STEP_M] from the previous one; the oldest points drop after [MAX_POINTS].
     */
    val trail = ArrayDeque<Pair<Double, Double>>()

    /**
     * About where the phone is, from Android's last known place or the network, until GPS has its
     * first fix (indoors that can take minutes). Only to open the map in the right area: never
     * part of the trace, the speed or the logs.
     */
    private val _rough = MutableStateFlow<Pair<Double, Double>?>(null)
    val rough: StateFlow<Pair<Double, Double>?> = _rough
    private var startedMs = 0L
    private var gotFix = false

    /** Forget the trace (Map tab "Clear"). */
    fun clearTrail() = trail.clear()

    private val listener = LocationListener { loc -> onLocation(loc) }

    private val roughListener = LocationListener { l -> if (real(l)) _rough.value = l.latitude to l.longitude }

    /** 0,0 (the Gulf of Guinea) means "unknown". */
    private fun real(l: Location) = l.latitude != 0.0 || l.longitude != 0.0

    private fun startRough() {
        try {
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.filter(::real).maxByOrNull { it.time }
                ?.let { _rough.value = it.latitude to it.longitude }
            if (gotFix) return
            val provider = when {
                Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> return
            }
            lm.requestLocationUpdates(provider, 5_000L, 0f, roughListener, Looper.getMainLooper())
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) { /* no such provider */ }
    }

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            sats = (0 until status.satelliteCount).count { status.usedInFix(it) }
        }
    }

    fun start() {
        if (running) return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, listener, Looper.getMainLooper())
            lm.registerGnssStatusCallback(gnss, android.os.Handler(Looper.getMainLooper()))
            running = true
            startedMs = System.currentTimeMillis(); gotFix = false
            startRough()
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) { /* no GPS provider */ }
    }

    fun stop() {
        if (!running) return
        lm.removeUpdates(listener)
        lm.removeUpdates(roughListener)
        lm.unregisterGnssStatusCallback(gnss)
        running = false
    }

    private fun onLocation(l: Location) {
        if (!real(l)) return
        val t = System.currentTimeMillis()
        if (!gotFix) {
            gotFix = true
            lm.removeUpdates(roughListener)
            AppLog.event("gps: first fix after ${(t - startedMs) / 1000} s, ±${l.accuracy.toInt()} m")
        }
        val kmh = if (l.hasSpeed()) l.speed * 3.6 else null
        var accel: Double? = null
        if (kmh != null) {
            val prev = lastSpeed
            val dt = (t - lastT) / 1000.0
            if (prev != null && dt in 0.2..3.0) accel = (kmh - prev) / 3.6 / dt
            lastSpeed = kmh; lastT = t
        }
        val prev = trail.lastOrNull()
        if (prev == null || distanceM(prev.first, prev.second, l.latitude, l.longitude) >= MIN_STEP_M) {
            trail.addLast(l.latitude to l.longitude)
            while (trail.size > MAX_POINTS) trail.removeFirst()
        }
        val fix = GpsFix(
            lat = l.latitude, lon = l.longitude,
            altitudeM = if (l.hasAltitude()) l.altitude else null,
            speedKmh = kmh,
            headingDeg = if (l.hasBearing()) l.bearing.toDouble() else null,
            accuracyM = if (l.hasAccuracy()) l.accuracy.toDouble() else null,
            satellites = sats,
        )
        store.update {
            it.copy(
                gps = Reading(fix, Source.PHONE, "GNSS", t),
                gpsAccelMs2 = accel?.let { a -> Reading(a, Source.PHONE, "GNSS", t) } ?: it.gpsAccelMs2,
            )
        }
    }

    companion object {
        const val MIN_STEP_M = 3.0
        const val MAX_POINTS = 20_000   // ≥ 60 km of trace

        /** Equirectangular distance; plenty for points a few meters apart. */
        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val x = Math.toRadians(lon2 - lon1) * Math.cos(Math.toRadians((lat1 + lat2) / 2))
            val y = Math.toRadians(lat2 - lat1)
            return Math.sqrt(x * x + y * y) * 6_371_000.0
        }

        /** Length of a trace in meters. */
        fun lengthM(points: List<Pair<Double, Double>>): Double =
            points.zipWithNext { a, b -> distanceM(a.first, a.second, b.first, b.second) }.sum()
    }
}
