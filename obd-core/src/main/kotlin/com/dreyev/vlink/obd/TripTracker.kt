package com.dreyev.vlink.obd

/**
 * Decides when a trip runs and when it has really ended, from whatever is known: the car's own
 * READY / engine signal, speed (car or GPS), charging, and Android's "left the vehicle". Pure
 * logic with times passed in; the app feeds it and turns the cameras on and off with [phase].
 *
 * A trip ends on the first of:
 *  - the car reports it is off (READY off) for [OFF_MS];
 *  - it is plugged in and charging, standing still, for [CHARGE_MS] (some cars keep READY on then);
 *  - a gas engine is off and the car stands still for [ENGINE_OFF_MS] (longer than a start-stop light);
 *  - the car had been reporting and went silent (adapter lost power or out of range), standing still, for [SILENT_MS];
 *  - Android says the phone left the vehicle, with no car signal and no movement for [LEFT_MS];
 *  - no car signal at all in this trip (GPS only) and no movement for [STILL_MS].
 */
class TripTracker {
    enum class Phase {
        /** No trip. */
        IDLE,
        /** Driving, or stopped with the car on: the cameras may run. */
        DRIVING,
        /** Standing for [PAUSE_MS] without a sign that the car is on: cameras off, trip not over yet. */
        PAUSED,
    }

    /** Why a trip ended. [certain]: the car itself said so, moments ago, so the driver is most likely still in it. */
    enum class End(val why: String, val certain: Boolean) {
        CAR_OFF("the car was switched off", true),
        CHARGING("the car is parked and charging", false),
        ENGINE_OFF("the engine is off", false),
        SILENT("the car stopped answering", false),
        LEFT("Android says the phone left the car", false),
        STILL("the phone hasn't moved", false),
    }

    var phase = Phase.IDLE; private set
    /** The car reported READY / engine on during this trip. */
    private var sawCar = false
    private var aliveMs = 0L        // last sign of a running trip (car on, or moving)
    private var movedMs = 0L        // last time it moved
    private var offSince = 0L
    private var chargeSince = 0L
    private var gpsSince = 0L       // GPS alone says it is moving, since
    private var leftMs = 0L
    /** Ended while charging: READY alone (it can stay on, or blink) doesn't start a trip until the car switched off or moved. */
    private var needMove = false

    /** Android's activity recognition: the phone is no longer in a vehicle. */
    fun leftVehicle(now: Long) { leftMs = now }

    /** Feed the current state, about once a second or on changes. Returns the reason when the trip ends with this call. */
    fun update(s: VehicleState, now: Long): End? {
        val engine = s.engine?.takeIf { now - it.timeMs < ENGINE_FRESH_MS }
        val on = engine?.value == EngineState.ON
        val off = engine?.value == EngineState.OFF
        val carKmh = s.speedKmh?.takeIf { now - it.timeMs < SPEED_FRESH_MS }?.value
        val gpsKmh = s.gps?.takeIf { now - it.timeMs < SPEED_FRESH_MS }?.value?.speedKmh
        val carMoves = (carKmh ?: 0.0) >= MOVING_KMH
        // GPS can jump while parked (garages): it only counts when the car has no say, and when it lasts.
        val gpsMoves = carKmh == null && !off && (gpsKmh ?: 0.0) >= MOVING_KMH
        gpsSince = if (gpsMoves) (if (gpsSince == 0L) now else gpsSince) else 0L
        val moves = carMoves || (gpsMoves && (phase == Phase.DRIVING || now - gpsSince >= GPS_START_MS))

        val power = s.hvPowerKw?.takeIf { now - it.timeMs < ENGINE_FRESH_MS }?.value
        // A parked car on the charger draws power into the battery; regen needs movement.
        val charging = power != null && power < CHARGING_KW && !gpsMoves && (carKmh ?: 0.0) < 1.0
        chargeSince = if (charging) (if (chargeSince == 0L) now else chargeSince) else 0L
        val plugged = charging && now - chargeSince >= CHARGE_MS

        if (moves) { movedMs = now; leftMs = 0L }
        if (moves || off) needMove = false
        if ((on && !plugged && !needMove) || moves) {
            if (phase == Phase.IDLE) { sawCar = false; leftMs = 0L; movedMs = now }
            phase = Phase.DRIVING
            aliveMs = now
            if (on) sawCar = true
            offSince = 0L
            return null
        }
        offSince = if (off) (if (offSince == 0L) now else offSince) else 0L
        if (phase == Phase.IDLE) return null

        val quiet = now - aliveMs
        val end = when {
            plugged -> End.CHARGING
            off && engine?.source == Source.MFR && now - offSince >= OFF_MS -> End.CAR_OFF
            off && now - offSince >= ENGINE_OFF_MS -> End.ENGINE_OFF
            !off && !on && sawCar && quiet >= SILENT_MS -> End.SILENT
            !on && leftMs != 0L && quiet >= LEFT_MS && now - movedMs >= LEFT_MS -> End.LEFT
            !on && !sawCar && quiet >= STILL_MS -> End.STILL
            else -> null
        }
        if (end != null) { phase = Phase.IDLE; offSince = 0L; leftMs = 0L; needMove = end == End.CHARGING; return end }
        if (quiet >= PAUSE_MS) phase = Phase.PAUSED
        return null
    }

    companion object {
        const val MOVING_KMH = 10.0
        const val ENGINE_FRESH_MS = 10_000L
        const val SPEED_FRESH_MS = 5_000L
        const val GPS_START_MS = 4_000L
        const val OFF_MS = 5_000L
        const val CHARGING_KW = -0.5
        const val CHARGE_MS = 60_000L
        const val ENGINE_OFF_MS = 150_000L
        const val SILENT_MS = 90_000L
        const val LEFT_MS = 30_000L
        const val STILL_MS = 5 * 60_000L
        const val PAUSE_MS = 60_000L
    }
}
