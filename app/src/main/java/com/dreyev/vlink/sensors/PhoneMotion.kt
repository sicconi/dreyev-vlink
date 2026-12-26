package com.dreyev.vlink.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.dreyev.vlink.obd.Accel3
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.VehicleStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.sqrt

/** Mount orientation: unit vectors in phone coordinates. */
data class MountCalibration(val up: FloatArray, val forward: FloatArray) {
    fun encode() = (up + forward).joinToString(",")

    companion object {
        fun decode(s: String?): MountCalibration? {
            val v = s?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return null
            return if (v.size == 6) MountCalibration(v.subList(0, 3).toFloatArray(), v.subList(3, 6).toFloatArray()) else null
        }
    }
}

enum class CalStep { IDLE, HOLD_STILL, BRAKE_GENTLY, DONE, FAILED }

/**
 * Phone IMU turned into vehicle axes (longitudinal, lateral, vertical) in g.
 * Without calibration it assumes the screen faces the driver (works for most dash mounts
 * in portrait or landscape). Calibration: car still (finds "up"), then a gentle
 * straight-line stop (finds "forward"), so the phone can sit at any angle.
 */
class PhoneMotion(context: Context, private val store: VehicleStore) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val hasGyro get() = gyro != null

    private val gravity = floatArrayOf(0f, 9.81f, 0f)
    private val lin = FloatArray(3)
    private val filt = DoubleArray(3)
    private var lastEmit = 0L
    var calibration: MountCalibration? = null

    private val _calStep = MutableStateFlow(CalStep.IDLE)
    val calStep: StateFlow<CalStep> = _calStep
    var onCalibrated: (MountCalibration) -> Unit = {}
    private val calSamples = mutableListOf<FloatArray>()
    private var calStart = 0L
    private var calUp: FloatArray? = null

    fun start() {
        // Raw accelerometer only. Android's "linear acceleration" subtracts a gravity estimate that
        // the sensor fusion keeps pulling toward the measured force, so a steady pull (a long
        // roundabout, a constant climb in speed) faded back to 0 g after a few seconds.
        val rate = SensorManager.SENSOR_DELAY_GAME
        if (accel != null) sm.registerListener(this, accel, rate)
        // Gyroscope for the maneuver detector: the car's turn rate around the mount's "up".
        if (gyro != null) sm.registerListener(this, gyro, rate)
    }

    @Volatile private var yawSmooth = 0.0
    @Volatile private var otherPeak = 0.0
    @Volatile private var lastUp: FloatArray? = null

    /** Car turn rate in °/s, + = turning left (0.1 s smoothing). */
    val yawDps get() = yawSmooth
    /** Lateral acceleration in g, + = toward the car's right (same filter as the G display). */
    val latG get() = filt[1]
    val longG get() = filt[0]
    val vertG get() = filt[2]

    /** Largest phone rotation (°/s) around the other two axes since the last call: a bumped or moved phone. */
    fun takeOtherAxisPeak(): Double { val v = otherPeak; otherPeak = 0.0; return v }

    private var lastGyroT = 0L
    private fun onGyro(e: SensorEvent) {
        val up = calibration?.up ?: lastUp ?: return
        val dt = if (lastGyroT == 0L) 0.02 else ((e.timestamp - lastGyroT) / 1e9).coerceIn(0.001, 0.2)
        lastGyroT = e.timestamp
        val w = e.values
        // Counter-clockwise about "up" (seen from above) is a left turn.
        val yaw = (w[0] * up[0] + w[1] * up[1] + w[2] * up[2]).toDouble()
        val ox = w[0] - yaw * up[0]; val oy = w[1] - yaw * up[1]; val oz = w[2] - yaw * up[2]
        val other = sqrt(ox * ox + oy * oy + oz * oz) * 180 / Math.PI
        if (other > otherPeak) otherPeak = other
        yawSmooth += dt / (0.1 + dt) * (yaw * 180 / Math.PI - yawSmooth)
    }

    fun stop() = sm.unregisterListener(this)

    /**
     * How the phone stands in its mount, as a display rotation (Surface.ROTATION_*), from which
     * way is up. Used for the road camera while the app is in the background, when the display
     * rotation no longer says how the phone is held. Null when unknown or lying flat.
     */
    fun mountRotation(): Int? {
        val up = calibration?.up ?: upEst ?: lastUp ?: return null
        val x = up[0]; val y = up[1]
        if (kotlin.math.abs(x) < 0.5f && kotlin.math.abs(y) < 0.5f) return null
        return if (kotlin.math.abs(x) > kotlin.math.abs(y)) (if (x > 0) android.view.Surface.ROTATION_90 else android.view.Surface.ROTATION_270)
        else (if (y > 0) android.view.Surface.ROTATION_0 else android.view.Surface.ROTATION_180)
    }

    fun beginCalibration() {
        calSamples.clear(); calUp = null
        calStart = System.currentTimeMillis()
        _calStep.value = CalStep.HOLD_STILL
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /**
     * "Up" in phone coordinates, as the mount holds it. Learned quickly while the car is stopped
     * (speed known and ~0) and only very slowly while driving, so sustained cornering or braking
     * isn't mistaken for a tilted phone. A saved calibration overrides it.
     */
    private var upEst: FloatArray? = null
    private var lastT = 0L
    private val smooth1 = DoubleArray(3)
    private val smooth2 = DoubleArray(3)

    /** Car speed if anything knows it (OBD first, then GPS), else null. */
    var speedKmh: () -> Double? = { null }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) { onGyro(e); return }
        if (e.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val raw = e.values
        val dt = if (lastT == 0L) 0.02 else ((e.timestamp - lastT) / 1e9).coerceIn(0.001, 0.2)
        lastT = e.timestamp
        // Slow average of the raw force, used by the calibration's "hold still" step.
        for (i in 0..2) gravity[i] += 0.1f * (raw[i] - gravity[i])
        val speed = speedKmh()
        val rawUp = norm(raw)
        val est = upEst
        upEst = if (est == null) rawUp else {
            val tau = when {
                speed != null && speed < 1.0 -> 1.5      // parked or at a light: relearn fast
                speed == null -> 40.0                    // no speed source at all: slow
                else -> 600.0                            // driving: practically fixed
            }
            val k = (dt / (tau + dt)).toFloat()
            norm(floatArrayOf(est[0] + k * (rawUp[0] - est[0]), est[1] + k * (rawUp[1] - est[1]), est[2] + k * (rawUp[2] - est[2])))
        }
        val up = calibration?.up ?: upEst!!
        lastUp = up
        val g = SensorManager.GRAVITY_EARTH
        // Acceleration of the car = measured force minus gravity along the mount's fixed "up".
        for (i in 0..2) lin[i] = raw[i] - g * up[i]
        calibrationStep()
        process(up, dt)
    }

    private fun process(up: FloatArray, dt: Double) {
        val cal = calibration
        // Default forward: out of the back of the phone (screen faces the driver), made horizontal.
        val fwd = cal?.forward ?: norm(reject(floatArrayOf(0f, 0f, -1f), up))
        val right = norm(cross(fwd, up))
        val g = SensorManager.GRAVITY_EARTH
        val v = doubleArrayOf(dot(lin, fwd) / g, dot(lin, right) / g, (dot(lin, up) + g) / g)
        // Two cascaded low-pass stages (0.1 s each, about 0.2 s total lag) take out road buzz and
        // motor vibration. 0.25 s stages felt "rubber-banded" in the car.
        val a = dt / (0.1 + dt)
        for (i in 0..2) {
            smooth1[i] += a * (v[i] - smooth1[i])
            smooth2[i] += a * (smooth1[i] - smooth2[i])
            filt[i] = smooth2[i]
        }
        val now = System.currentTimeMillis()
        if (now - lastEmit >= 50) {
            lastEmit = now
            store.update { it.copy(phoneAccel = Reading(Accel3(filt[0], filt[1], filt[2]), Source.PHONE, "IMU", now)) }
        }
    }

    private fun calibrationStep() {
        val now = System.currentTimeMillis()
        when (_calStep.value) {
            CalStep.HOLD_STILL -> {
                calSamples += gravity.copyOf()
                if (now - calStart > 2_000) {
                    val avg = FloatArray(3)
                    calSamples.forEach { for (i in 0..2) avg[i] += it[i] / calSamples.size }
                    calUp = norm(avg); calSamples.clear(); calStart = now
                    _calStep.value = CalStep.BRAKE_GENTLY
                }
            }
            CalStep.BRAKE_GENTLY -> {
                val up = calUp ?: return
                val h = reject(lin, up)
                if (len(h) > 0.8f) calSamples += h.copyOf()    // > ~0.08 g of horizontal accel
                if (calSamples.size > 40) {
                    val avg = FloatArray(3)
                    calSamples.forEach { for (i in 0..2) avg[i] += it[i] }
                    // Braking accelerates the car backwards, so forward is the opposite direction.
                    val fwd = norm(floatArrayOf(-avg[0], -avg[1], -avg[2]))
                    val c = MountCalibration(up, fwd)
                    calibration = c
                    onCalibrated(c)
                    _calStep.value = CalStep.DONE
                } else if (now - calStart > 20_000) {
                    _calStep.value = CalStep.FAILED
                }
            }
            else -> Unit
        }
    }

    private fun dot(a: FloatArray, b: FloatArray) = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).toDouble()
    private fun len(a: FloatArray) = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
    private fun norm(a: FloatArray): FloatArray { val l = len(a).takeIf { it > 1e-6f } ?: 1f; return floatArrayOf(a[0] / l, a[1] / l, a[2] / l) }
    private fun cross(a: FloatArray, b: FloatArray) =
        floatArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
    private fun reject(v: FloatArray, n: FloatArray): FloatArray {
        val d = dot(v, n).toFloat(); return floatArrayOf(v[0] - d * n[0], v[1] - d * n[1], v[2] - d * n[2])
    }
}
