package com.dreyev.vlink.obd

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Connects to the adapter, discovers what the car supports, then polls PIDs in a
 * priority schedule. An ELM327 over Bluetooth manages ~10–20 requests/s in total, so
 * speed/RPM/pedals/brake are polled most often and VIN/odometer/temperature rarely.
 */
class ObdPoller(
    private val elm: Elm327,
    private val store: VehicleStore,
    private val transportName: String,
    private val transportKind: String,
    private val simulated: Boolean,
    /** Chooses the manufacturer profile once the car is identified (VIN, petrol/diesel or electric). */
    private val pickProfile: (CarIdentity) -> ManufacturerProfile,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val fastMode: () -> Boolean = { true },
    private val highwayFocus: () -> Boolean = { true },
) {
    private class Item(
        val key: String,
        var intervalMs: Long,
        val header: String? = null,
        /** Keeps its rate at highway speed (steering, turn signals, speed); everything else slows down. */
        val keepAtSpeed: Boolean = false,
        val action: suspend () -> ObdResult,
    ) {
        var lastRun = 0L
        var misses = 0
        val baseInterval = intervalMs
        // Achieved rate, logged every 30 s so car tests show what each request really gets.
        var runs = 0
    }

    private val accel = SpeedDerivative()
    private var supported: Set<Int> = emptySet()
    private var profile: ManufacturerProfile = ManufacturerProfile.NONE
    private var queryCount = 0
    private var rateWindowStart = 0L
    private var statsWindowStart = 0L
    // Turn lamps blink (~0.35 s on, ~0.35 s off), so a single sample can land in the dark
    // half. Hold "on" for a little over one blink period after the last lit sample.
    private var lastLeftOn = Long.MIN_VALUE / 2
    private var lastRightOn = Long.MIN_VALUE / 2
    // Fast steering source: its zero can sit a few degrees off the main sensor, so learn the offset.
    private var fastSteer: Pair<Double, Long>? = null
    private var mainSteer: Pair<Double, Long>? = null
    private var steerOffset: Double? = null
    private var highway = false

    suspend fun run() {
        store.updateLink { it.copy(state = LinkState.INITIALIZING, deviceName = transportName, transport = transportKind, simulated = simulated, message = "Initializing adapter…") }
        val info = elm.initialize()
        log("ELM ${info.version}, ${info.protocol}, ${info.voltage} V")
        info.voltage?.let { v -> store.update { it.copy(batteryV = Reading(v, Source.OBD, "ATRV", clock())) } }

        supported = discoverSupported()
        // Adapter plugged in but the car is off (or still asleep): nothing answers yet. Deciding
        // now would lock in "combustion, no profile" for the whole session, so wait for the car.
        // A car that is still waking up (door opened, not READY yet) can answer with PID 01 alone:
        // that is not the car's real list, and locking it in left the session connected with no data.
        var protocolName = info.protocol
        if (!carAwake(supported)) {
            log(if (supported.isEmpty()) "car not answering yet (switched off?), waiting for it" else "car still waking up (only PID 01 listed), waiting for it")
            while (!carAwake(supported) && currentCoroutineContext().isActive) {
                store.updateLink { it.copy(state = LinkState.CONNECTING, message = "Adapter ready · waiting for the car to switch on") }
                elm.voltage()?.let { v -> store.update { it.copy(batteryV = Reading(v, Source.OBD, "ATRV", clock())) } }
                delay(CAR_WAIT_MS)
                supported = discoverSupported()
            }
            protocolName = elm.refreshProtocol()
            log("car is on: $protocolName")
        }
        log("supported PIDs: ${supported.sorted().joinToString { StandardPids.hex(it) }}")

        val vin = readVin()
        val (ev, why) = detectEv()
        log("powertrain: ${if (ev) "electric" else "combustion/hybrid"} ($why)")
        profile = pickProfile(CarIdentity(vin, ev, why))
        for (c in profile.initCommands) elm.command(c)
        store.update { it.copy(profileName = profile.name, isEv = profile.isEv || ev, powertrainNote = (if (ev) "Electric" else "Combustion / hybrid") + " · " + why) }
        val note = if (fastMode()) {
            val probe = profile.pids.filter { it.header != null }.minByOrNull { it.intervalMs }
            try { elm.tuneUp(probe?.header, probe?.request) } catch (e: Exception) { log("speed check failed: ${e.message}"); null }
        } else "Standard mode (fast adapter mode is off)"
        store.updateLink {
            it.copy(state = LinkState.CONNECTED, elmVersion = info.version, protocol = protocolName, message = null, adapterNote = note)
        }

        val items = buildSchedule()
        rateWindowStart = clock()
        var lastCarReply = clock()
        while (currentCoroutineContext().isActive) {
            val now = clock()
            // The Bluetooth link can stay up while the car stops answering (it went to sleep, or the
            // adapter lost the bus). Showing "connected" with no data helps no one: start over, the
            // same as tapping Connect again. If the car is really off, the new session waits for it.
            if (now - lastCarReply > SILENT_MS) {
                log("no reply from the car for ${(now - lastCarReply) / 1000} s, reconnecting")
                throw CarSilentException()
            }
            // Highway focus: above 50 km/h (off again below 45) the slow items wait three times
            // longer, so steering and turn signals are read more often for the maneuver detector.
            val speed = store.state.value.speedKmh?.takeIf { now - it.timeMs < 3_000 }?.value
            highway = when {
                !highwayFocus() || speed == null -> false
                speed > HIGHWAY_ON_KMH -> true
                speed < HIGHWAY_OFF_KMH -> false
                else -> highway
            }
            fun interval(i: Item) = if (highway && !i.keepAtSpeed) i.intervalMs * 3 else i.intervalMs
            // Most overdue first, but a due request on the header already set wins if it is
            // nearly as overdue: switching headers costs two extra adapter round trips.
            val ready = items.filter { now - it.lastRun >= interval(it) }
            fun urgency(i: Item) = (now - i.lastRun).toDouble() / interval(i)
            val top = ready.maxByOrNull(::urgency)
            if (top == null) { delay(5); continue }
            val sameHeader = ready.filter { it.header == elm.currentHeader }.maxByOrNull(::urgency)
            val due = if (sameHeader != null && urgency(sameHeader) >= urgency(top) * 0.7) sameHeader else top
            due.lastRun = now
            val r = due.action()
            queryCount++
            due.runs++
            when (r) {
                is ObdResult.Data -> {
                    due.misses = 0; due.intervalMs = due.baseInterval
                    if (due.key != "ATRV") lastCarReply = clock()   // the adapter's own voltage is not the car
                }
                else -> {
                    due.misses++
                    // After 3 misses, treat as unsupported but re-check every 30 s.
                    if (due.misses >= 3) due.intervalMs = maxOf(due.baseInterval, 30_000)
                }
            }
            if (now - rateWindowStart >= 2_000) {
                val hz = queryCount * 1000.0 / (now - rateWindowStart)
                store.updateLink { it.copy(pollHz = hz) }
                queryCount = 0; rateWindowStart = now
            }
            if (statsWindowStart == 0L) statsWindowStart = now
            if (now - statsWindowStart >= 30_000) {
                val secs = (now - statsWindowStart) / 1000.0
                log("poll rates${if (highway) " (highway focus)" else ""} (avg ms between reads, wanted): " + items.filter { it.runs > 0 }.joinToString("; ") {
                    "${it.key} ${(secs * 1000 / it.runs).toInt()}/${it.intervalMs}"
                })
                elm.shortcuts().takeIf { it.isNotEmpty() }?.let { log("reply-count shortcuts: " + it.entries.joinToString { (k, v) -> "$k+$v" }) }
                items.forEach { it.runs = 0 }
                statsWindowStart = now
            }
        }
    }

    private suspend fun discoverSupported(): Set<Int> {
        val out = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0xA0) {
            // Several ECUs answer a broadcast; the Ioniq's gateway often answers first with
            // PID 01 alone. Union every ECU's list, or the car looks asleep while driving.
            val req = "01" + StandardPids.hex(base)
            val raw = elm.queryRaw(req)
            val all = Elm327.parseEach(raw.raw, "41" + StandardPids.hex(base))
            if (all.isEmpty()) break
            val s = all.flatMap { StandardPids.supported(base, it) }.toSet()
            out += s
            if (base + 0x20 !in s) break
            base += 0x20
        }
        return out
    }

    /**
     * Petrol/diesel/hybrid vs battery-electric:
     *  1. standard PID 51 (fuel type) when the car reports it: 8 = electric;
     *  2. engines always answer PID 0C (RPM), so a car that lists PIDs but not 0C is electric;
     *  3. otherwise ask the Hyundai/Kia EV battery module (7E4, 220101), which only EVs have.
     */
    private suspend fun detectEv(): Pair<Boolean, String> {
        if (StandardPids.FUEL_TYPE in supported) {
            val r = elm.query("0151")
            if (r is ObdResult.Data && r.bytes.isNotEmpty()) {
                val ft = r.bytes[0]
                return (ft == 8) to "fuel type PID 51 = ${StandardPids.fuelTypeName(ft)}"
            }
        }
        if (StandardPids.RPM in supported) return false to "engine RPM PID supported"
        if (supported.isNotEmpty()) return true to "no engine RPM PID"
        val r = elm.query("220101", header = "7E4", timeoutMs = 2_000)
        return if (r is ObdResult.Data && r.bytes.size > 40) true to "EV battery module answered"
        else false to "no EV battery module found"
    }

    private suspend fun readVin(): String? {
        val r = elm.query("0902", timeoutMs = 3_000)
        val vin = (r as? ObdResult.Data)?.let { Vin.decode(it.bytes) }
        if (vin != null) store.update { it.copy(vin = Reading(vin, Source.OBD, "09 02", clock())) }
        return vin
    }

    private fun std(pid: Int, intervalMs: Long, apply: (IntArray, Long) -> Unit): Item? {
        if (supported.isNotEmpty() && pid !in supported) return null
        return Item("01" + StandardPids.hex(pid), intervalMs, keepAtSpeed = pid == StandardPids.SPEED) {
            val r = elm.query("01" + StandardPids.hex(pid))
            if (r is ObdResult.Data && r.bytes.isNotEmpty()) {
                try { apply(r.bytes, clock()) } catch (e: IndexOutOfBoundsException) { log("short reply for ${StandardPids.hex(pid)}") }
            }
            r
        }
    }

    private fun buildSchedule(): List<Item> {
        val items = mutableListOf<Item>()
        std(StandardPids.SPEED, 100) { b, t ->
            val kmh = StandardPids.speedKmh(b)
            val g = accel.add(kmh, t)
            store.update {
                it.copy(
                    speedKmh = Reading(kmh, Source.OBD, "0D", t),
                    speedDerivedLongG = g?.let { v -> Reading(v, Source.EST, "Δ speed", t) } ?: it.speedDerivedLongG,
                )
            }
        }?.let(items::add)

        // RPM also drives engine on/off.
        items += Item("010C", 150) {
            val r = elm.query("010C")
            val t = clock()
            when (r) {
                is ObdResult.Data -> if (r.bytes.size >= 2) {
                    val rpm = StandardPids.rpm(r.bytes)
                    store.update {
                        it.copy(
                            rpm = Reading(rpm, Source.OBD, "0C", t),
                            engine = Reading(if (rpm > 300) EngineState.ON else EngineState.OFF, Source.OBD, "0C", t),
                        )
                    }
                }
                is ObdResult.NoData -> if (!profile.isEv) store.update { it.copy(engine = Reading(EngineState.OFF, Source.OBD, "no ECU reply", t)) }
                is ObdResult.Failure -> Unit
            }
            r
        }

        val pedalPid = if (supported.isEmpty() || StandardPids.PEDAL_D in supported) StandardPids.PEDAL_D else StandardPids.THROTTLE
        std(pedalPid, 150) { b, t ->
            store.update { it.copy(pedalPct = Reading(StandardPids.percent(b), Source.OBD, StandardPids.hex(pedalPid), t)) }
        }?.let(items::add)
        std(StandardPids.LOAD, 400) { b, t ->
            store.update { it.copy(engineLoadPct = Reading(StandardPids.percent(b), Source.OBD, "04", t)) }
        }?.let(items::add)
        // Fuel use for efficiency (engines only): the car's own fuel rate, else air flow.
        if (!profile.isEv) {
            val rate = std(StandardPids.FUEL_RATE, 500) { b, t ->
                store.update { it.copy(fuelRateLph = Reading(StandardPids.fuelRateLph(b), Source.OBD, "5E", t)) }
            }
            if (rate != null && StandardPids.FUEL_RATE in supported) items += rate
            else std(StandardPids.MAF, 500) { b, t ->
                store.update { it.copy(fuelRateLph = Reading(EfficiencyTracker.fuelLphFromMaf(StandardPids.mafGs(b)), Source.EST, "MAF", t)) }
            }?.let(items::add)
        }
        std(StandardPids.RUNTIME, 1_000) { b, t ->
            store.update { it.copy(runTimeS = Reading(StandardPids.runtimeS(b), Source.OBD, "1F", t)) }
        }?.let(items::add)
        std(StandardPids.AMBIENT, 10_000) { b, t ->
            store.update { it.copy(ambientC = Reading(StandardPids.ambientC(b), Source.OBD, "46", t)) }
        }?.let(items::add)

        val hasMfrOdo = profile.pids.any { it.signal == MfrSignal.ODOMETER }
        if (!hasMfrOdo || StandardPids.ODOMETER in supported) {
            std(StandardPids.ODOMETER, 30_000) { b, t ->
                store.update { it.copy(odometerKm = Reading(StandardPids.odometerKm(b), Source.OBD, "A6", t)) }
            }?.let(items::add)
        }

        items += Item("ATRV", 5_000) {
            val v = try { elm.voltage() } catch (e: ElmTimeoutException) { null }
            if (v != null) {
                store.update { it.copy(batteryV = Reading(v, Source.OBD, "ATRV", clock())) }
                ObdResult.Data(intArrayOf())
            } else ObdResult.NoData("no voltage")
        }

        // One request per (module, PID): many signals often share a reply (e.g. all four TPMS corners).
        val groups = profile.pids
            .filterNot { it.signal == MfrSignal.ODOMETER && StandardPids.ODOMETER in supported }
            .groupBy { Triple(it.header, it.request, it.responsePrefix) }
        for ((key, pids) in groups) {
            val (header, request, prefix) = key
            val keep = pids.any { it.signal in KEEP_AT_SPEED }
            items += Item("MFR ${header ?: ""} $request", pids.minOf { it.intervalMs }, header, keep) {
                val r = elm.query(request, header = header, prefix = prefix, timeoutMs = 2_000)
                if (r is ObdResult.Data) {
                    val t = clock()
                    for (p in pids) {
                        try {
                            if (r.bytes.size >= p.formula.bytesNeeded) applyMfr(p, p.toMetric(p.formula.eval(r.bytes)), t)
                        } catch (e: Exception) { log("formula ${p.signal.id}: ${e.message}") }
                    }
                }
                r
            }
        }
        return items
    }

    private fun applyMfr(p: MfrPid, v: Double, t: Long) {
        val tag = p.header ?: ""
        fun num() = Reading(v, Source.MFR, tag, t)
        // TPMS sends 0 (pressure) and a raw 0 (temperature, -50 °C after the offset) for a sensor it
        // hasn't heard from: show "no signal", not a flat tire.
        fun tirePressure() = if (v < 1.0) null else num()
        fun tireTemp() = if (v <= -49.5) null else num()
        fun bool() = Reading(v != 0.0, Source.MFR, tag, t)
        when (p.signal) {
            MfrSignal.BRAKE_PEDAL -> store.update { it.copy(brakePedalOn = bool()) }
            MfrSignal.BRAKE_PRESSURE -> {
                val front = BrakeEstimator.caliperKn(v, profile.brakes.frontPistonAreaCm2)
                val rear = BrakeEstimator.caliperKn(v, profile.brakes.rearPistonAreaCm2)
                store.update { s ->
                    s.copy(
                        brakePressureBar = num(),
                        caliperFrontKn = Reading(front, Source.EST, "", t),
                        caliperRearKn = Reading(rear, Source.EST, "", t),
                        // If the car has no brake switch PID, infer pedal from pressure.
                        brakePedalOn = if (profile.pids.none { it.signal == MfrSignal.BRAKE_PEDAL })
                            Reading(v > 2.0, Source.EST, "from pressure", t) else s.brakePedalOn,
                        tires = s.tires.mapValues { (c, ts) ->
                            ts.copy(caliperForceKn = Reading(if (c == Corner.FL || c == Corner.FR) front else rear, Source.EST, "", t))
                        },
                    )
                }
            }
            MfrSignal.STEERING_ANGLE -> {
                mainSteer = v to t
                fastSteer?.let { (fv, ft) ->
                    if (kotlin.math.abs(t - ft) < 250) steerOffset = steerOffset?.let { it * 0.8 + (v - fv) * 0.2 } ?: (v - fv)
                }
                // The fast source drives the gauge while it is alive; the main one fills in otherwise.
                if (fastSteer?.let { t - it.second < 700 } != true) store.update { it.copy(steeringDeg = num()) }
            }
            MfrSignal.STEERING_ANGLE_FAST -> {
                fastSteer = v to t
                val mainAlive = mainSteer?.let { t - it.second < 3_000 } == true
                // Until the offset is known, wait for the main sensor if it is answering.
                if (steerOffset != null || !mainAlive) store.update { it.copy(steeringDeg = Reading(v + (steerOffset ?: 0.0), Source.MFR, tag, t)) }
            }
            MfrSignal.STEERING_ANGLE_ALT -> store.update {
                val cur = it.steeringDeg
                // Primary source wins while it is fresh; otherwise the alternate keeps the gauge alive.
                if (cur != null && cur.tag != tag && t - cur.timeMs < 1_500) it else it.copy(steeringDeg = num())
            }
            MfrSignal.WHEEL_SPEED_FL -> store.updateTire(Corner.FL) { it.copy(wheelSpeedKmh = num()) }
            MfrSignal.WHEEL_SPEED_FR -> store.updateTire(Corner.FR) { it.copy(wheelSpeedKmh = num()) }
            MfrSignal.WHEEL_SPEED_RL -> store.updateTire(Corner.RL) { it.copy(wheelSpeedKmh = num()) }
            MfrSignal.WHEEL_SPEED_RR -> store.updateTire(Corner.RR) { it.copy(wheelSpeedKmh = num()) }
            MfrSignal.TIRE_PRESSURE_FL -> store.updateTire(Corner.FL) { it.copy(pressureKpa = tirePressure(), sensorSilent = v < 1.0) }
            MfrSignal.TIRE_PRESSURE_FR -> store.updateTire(Corner.FR) { it.copy(pressureKpa = tirePressure(), sensorSilent = v < 1.0) }
            MfrSignal.TIRE_PRESSURE_RL -> store.updateTire(Corner.RL) { it.copy(pressureKpa = tirePressure(), sensorSilent = v < 1.0) }
            MfrSignal.TIRE_PRESSURE_RR -> store.updateTire(Corner.RR) { it.copy(pressureKpa = tirePressure(), sensorSilent = v < 1.0) }
            MfrSignal.TPMS_ID_FL, MfrSignal.TPMS_ID_FR, MfrSignal.TPMS_ID_RL, MfrSignal.TPMS_ID_RR -> {
                val c = when (p.signal) { MfrSignal.TPMS_ID_FL -> Corner.FL; MfrSignal.TPMS_ID_FR -> Corner.FR; MfrSignal.TPMS_ID_RL -> Corner.RL; else -> Corner.RR }
                // 0 and FFFFFFFF mean "no sensor learned" for that slot.
                if (v > 0 && v < 4294967295.0) store.updateTire(c) { it.copy(sensorId = Reading(v.toLong(), Source.MFR, tag, t)) }
            }
            MfrSignal.TIRE_TEMP_FL -> store.updateTire(Corner.FL) { it.copy(tempC = tireTemp()) }
            MfrSignal.TIRE_TEMP_FR -> store.updateTire(Corner.FR) { it.copy(tempC = tireTemp()) }
            MfrSignal.TIRE_TEMP_RL -> store.updateTire(Corner.RL) { it.copy(tempC = tireTemp()) }
            MfrSignal.TIRE_TEMP_RR -> store.updateTire(Corner.RR) { it.copy(tempC = tireTemp()) }
            MfrSignal.TURN_LEFT -> {
                if (v != 0.0) lastLeftOn = t
                store.update { it.copy(turnLeft = Reading(t - lastLeftOn < TURN_HOLD_MS, Source.MFR, tag, t)) }
            }
            MfrSignal.TURN_RIGHT -> {
                if (v != 0.0) lastRightOn = t
                store.update { it.copy(turnRight = Reading(t - lastRightOn < TURN_HOLD_MS, Source.MFR, tag, t)) }
            }
            MfrSignal.BELT_DRIVER -> store.update { it.copy(beltDriver = bool()) }
            MfrSignal.BELT_PASSENGER -> store.update { it.copy(beltPassenger = bool()) }
            MfrSignal.ACCEL_LONG -> store.update {
                val prev = it.carAccel?.value
                it.copy(carAccel = Reading(Accel3(v, prev?.latG ?: Double.NaN, Double.NaN), Source.MFR, "ESC", t))
            }
            MfrSignal.ACCEL_LAT -> store.update {
                val prev = it.carAccel?.value
                it.copy(carAccel = Reading(Accel3(prev?.longG ?: Double.NaN, v, Double.NaN), Source.MFR, "ESC", t))
            }
            MfrSignal.ODOMETER -> store.update { it.copy(odometerKm = num()) }
            MfrSignal.VEHICLE_SPEED -> {
                val g = accel.add(v, t)
                store.update {
                    if (it.speedKmh?.source == Source.OBD && it.speedKmh.isFresh(t)) it
                    else it.copy(speedKmh = num(), speedDerivedLongG = g?.let { x -> Reading(x, Source.EST, "Δ speed", t) } ?: it.speedDerivedLongG)
                }
            }
            MfrSignal.AMBIENT_TEMP -> store.update { if (it.ambientC?.source == Source.OBD) it else it.copy(ambientC = num()) }
            MfrSignal.ACCEL_PEDAL -> store.update { if (it.pedalPct?.source == Source.OBD && it.pedalPct.isFresh(t)) it else it.copy(pedalPct = num()) }
            MfrSignal.READY -> store.update { it.copy(engine = Reading(if (v != 0.0) EngineState.ON else EngineState.OFF, Source.MFR, "READY", t)) }
            MfrSignal.MOTOR_RPM_FRONT -> store.update { it.copy(motorRpmFront = num()) }
            MfrSignal.MOTOR_RPM_REAR -> store.update { it.copy(motorRpmRear = num()) }
            MfrSignal.REAR_MOTOR_POWER -> store.update { it.copy(rearMotorKw = num()) }
            MfrSignal.BATTERY_SOC -> store.update { it.copy(socPct = num()) }
            MfrSignal.BATTERY_CURRENT -> store.update { s ->
                val p = s.hvVoltageV?.let { u -> Reading(u.value * v / 1000.0, Source.MFR, tag, t) }
                s.copy(hvCurrentA = num(), hvPowerKw = p ?: s.hvPowerKw)
            }
            MfrSignal.BATTERY_VOLTAGE -> store.update { s ->
                val p = s.hvCurrentA?.let { i -> Reading(i.value * v / 1000.0, Source.MFR, tag, t) }
                s.copy(hvVoltageV = num(), hvPowerKw = p ?: s.hvPowerKw)
            }
            MfrSignal.AUX_BATTERY_VOLTAGE -> store.update { it.copy(batteryV = num()) }
            MfrSignal.BATTERY_TEMP -> store.update { it.copy(batteryTempC = num()) }
            MfrSignal.BATTERY_TEMP_MAX -> store.update { it.copy(batteryTempMaxC = num()) }
            MfrSignal.BATTERY_TEMP_MIN -> store.update { it.copy(batteryTempMinC = num()) }
        }
    }

    companion object {
        private const val TURN_HOLD_MS = 900L
        const val HIGHWAY_ON_KMH = 50.0
        const val HIGHWAY_OFF_KMH = 45.0
        private val KEEP_AT_SPEED = setOf(
            MfrSignal.STEERING_ANGLE, MfrSignal.STEERING_ANGLE_FAST, MfrSignal.TURN_LEFT, MfrSignal.TURN_RIGHT, MfrSignal.VEHICLE_SPEED,
        )
        /** How often to look again for a car that is switched off. */
        var CAR_WAIT_MS = 4_000L
        /** No reply from any car module for this long while connected: reconnect. */
        var SILENT_MS = 15_000L

        /** A real reply lists more than PID 01 (every car supports 0C or 0D and the like). */
        fun carAwake(supported: Set<Int>) = supported.any { it != 0x01 }
    }
}

/** The car stopped answering while the adapter link stayed up. */
class CarSilentException : Exception("No reply from the car")
