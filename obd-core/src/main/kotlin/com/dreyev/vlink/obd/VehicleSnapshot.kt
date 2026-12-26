package com.dreyev.vlink.obd

import java.util.Locale

/**
 * Everything the app knows about the car right now, as short "name: value unit (source)" lines,
 * in the person's units. The voice assistant gets this with each question, so it can answer
 * about any signal, not only what the cards show. Values older than [STALE_MS] are marked old.
 */
object VehicleSnapshot {
    const val STALE_MS = 10_000L

    fun describe(s: VehicleState, u: UnitPrefs, now: Long = System.currentTimeMillis(), extra: List<String> = emptyList()): String {
        val out = ArrayList<String>()
        fun <T> add(name: String, r: Reading<T>?, f: (T) -> String) {
            if (r == null) return
            val age = now - r.timeMs
            val old = if (age > STALE_MS) " [${age / 1000} s old]" else ""
            out += "$name: ${f(r.value)} (${r.label})$old"
        }
        fun n(v: Double, d: Int) = String.format(Locale.US, "%.${d}f", v)

        out += "Units: ${if (u.imperial) "imperial" else "metric"}, ${u.tempUnit}"
        out += "Adapter link: ${s.link.state.name.lowercase()}" + listOfNotNull(s.link.deviceName, s.link.protocol, if (s.link.simulated) "demo mode (simulated car)" else null)
            .joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }
        s.profileName?.let { out += "Vehicle profile: $it" }
        s.powertrainNote?.let { out += "Powertrain: $it" }
        out += "Electric vehicle: ${if (s.isEv) "yes" else "no"}"
        add("VIN", s.vin) { it }
        add("Car on (READY / engine)", s.engine) { it.name.lowercase() }
        add("Speed", s.speedKmh) { "${n(u.speed(it), 0)} ${u.speedUnit}" }
        add("Engine RPM", s.rpm) { n(it, 0) }
        add("Front motor RPM", s.motorRpmFront) { n(it, 0) }
        add("Rear motor RPM", s.motorRpmRear) { n(it, 0) }
        add("Accelerator pedal", s.pedalPct) { "${n(it, 0)} %" }
        add("Engine load", s.engineLoadPct) { "${n(it, 0)} %" }
        add("Brake pedal pressed", s.brakePedalOn) { if (it) "yes" else "no" }
        add("Brake pressure", s.brakePressureBar) { "${n(u.brakePressure(it), 0)} ${u.brakePressureUnit}" }
        add("Steering angle (+ = right)", s.steeringDeg) { "${n(it, 0)}°" }
        add("Left turn signal", s.turnLeft) { if (it) "on" else "off" }
        add("Right turn signal", s.turnRight) { if (it) "on" else "off" }
        add("Driver seat belt", s.beltDriver) { if (it) "buckled" else "unbuckled" }
        add("Passenger seat belt", s.beltPassenger) { if (it) "buckled" else "unbuckled" }
        add("Outside temperature", s.ambientC) { u.fmtTemp(it) }
        add("Odometer", s.odometerKm) { "${u.fmtOdometer(it)} ${u.distanceUnit}" }
        add("Engine run time", s.runTimeS) { UnitPrefs.duration(it) }
        add("12 V battery", s.batteryV) { "${n(it, 1)} V" }
        add("Fuel rate", s.fuelRateLph) { if (u.imperial) "${n(it / 3.785411784, 2)} gal/h" else "${n(it, 1)} L/h" }
        add("HV battery charge (SoC)", s.socPct) { "${n(it, 1)} %" }
        add("HV battery voltage", s.hvVoltageV) { "${n(it, 0)} V" }
        add("HV battery current (+ = discharging)", s.hvCurrentA) { "${n(it, 0)} A" }
        add("HV battery power (+ = discharging)", s.hvPowerKw) { "${n(it, 1)} kW" }
        add("Rear motor power", s.rearMotorKw) { "${n(it, 1)} kW" }
        add("Front motor power", s.frontMotorKwEst(now)) { "${n(it, 1)} kW" }
        add("HV battery temperature (average)", s.batteryTempC) { u.fmtTemp(it) }
        add("HV battery hottest module", s.batteryTempMaxC) { u.fmtTemp(it) }
        add("HV battery coldest module", s.batteryTempMinC) { u.fmtTemp(it) }
        for ((c, t) in s.tires) {
            add("${c.label} tire pressure", t.pressureKpa) { "${u.fmtTire(it)} ${u.tirePressureUnit}" }
            add("${c.label} tire temperature", t.tempC) { u.fmtTemp(it) }
            add("${c.label} wheel speed", t.wheelSpeedKmh) { "${n(u.speed(it), 0)} ${u.speedUnit}" }
            add("${c.label} brake caliper force (estimate)", t.caliperForceKn) { u.fmtForce(it) }
            add("${c.label} TPMS sensor ID", t.sensorId) { TpmsSensors.hex(it) }
            if (t.sensorSilent) out += "${c.label} TPMS sensor: no reading from the sensor"
        }
        add("Longitudinal acceleration (+ = speeding up)", s.longitudinal(now)) { UnitPrefs.signedG(it) }
        add("Lateral acceleration (+ = right)", s.lateral(now)) { UnitPrefs.signedG(it) }
        add("Vertical acceleration", s.vertical()) { "${n(it, 2)} g" }
        add("Posted speed limit (OpenStreetMap; may be outdated, no work zones)", s.speedLimit) { l ->
            "${l.signValue} ${if (l.mph) "mph" else "km/h"}" + (l.road?.let { " on $it" } ?: "")
        }
        add("GPS", s.gps) { g ->
            listOfNotNull(
                "lat ${n(g.lat, 5)}, lon ${n(g.lon, 5)}",
                g.altitudeM?.let { "altitude ${u.fmtAltitude(it)}" },
                g.speedKmh?.let { "speed ${n(u.speed(it), 0)} ${u.speedUnit}" },
                g.headingDeg?.let { "heading ${n(it, 0)}° ${UnitPrefs.compass(it)}" },
                g.accuracyM?.let { "±${n(it, 0)} m" },
                g.satellites?.let { "$it satellites" },
            ).joinToString(", ")
        }
        s.efficiency?.let { e ->
            val unit = u.efficiencyUnit(e.electric)
            out += "Efficiency now: ${u.fmtEfficiency(e.instant, e.electric)} $unit" + (if (e.recovering) " (regenerating)" else "") + (if (e.charging) " (charging)" else "")
            out += "Efficiency this trip: ${u.fmtEfficiency(e.trip, e.electric)} $unit over ${u.fmtDistance(e.tripKm)} ${u.distanceUnit}"
            out += "Efficiency long term: ${u.fmtEfficiency(e.lifetime, e.electric)} $unit over ${u.fmtDistance(e.lifetimeKm)} ${u.distanceUnit}" + (if (e.estimated) " (fuel estimated from air flow)" else "")
        }
        out += extra
        return out.joinToString("\n")
    }
}
