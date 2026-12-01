package com.dreyev.vlink.obd

/**
 * Energy efficiency, stored metric: km per kWh (electric) or km per litre (fuel).
 * Higher is better internally; [UnitPrefs] converts for display (mi/kWh, kWh/100 km, mpg, L/100 km).
 */
data class Efficiency(
    val electric: Boolean,
    /** Last few seconds; null when stopped or there is too little data. */
    val instant: Double?,
    /** True while the car regenerates (net energy flowing back into the battery) or coasts with fuel cut. */
    val recovering: Boolean,
    val trip: Double?,
    val tripKm: Double,
    val lifetime: Double?,
    val lifetimeKm: Double,
    /** Fuel use worked out from air flow rather than reported by the car. */
    val estimated: Boolean,
    /** Parked with energy flowing into the battery: plugged in. Never counted in the averages. */
    val charging: Boolean = false,
)

/** Running totals kept across app restarts. */
data class EfficiencyTotals(val km: Double = 0.0, val energy: Double = 0.0)

/**
 * Integrates distance and energy from samples taken a few times a second.
 * Energy is kWh for electric cars (net: regen counts back) and litres for fuel cars.
 */
class EfficiencyTracker(private var lifetimeBase: EfficiencyTotals = EfficiencyTotals()) {
    private var lastT = 0L
    private var tripKm = 0.0
    private var tripEnergy = 0.0
    private val window = ArrayDeque<Triple<Long, Double, Double>>() // time, km, energy

    /** Totals to persist: everything before this trip plus this trip so far. */
    val lifetimeTotals get() = EfficiencyTotals(lifetimeBase.km + tripKm, lifetimeBase.energy + tripEnergy)

    fun resetTrip() {
        lifetimeBase = lifetimeTotals
        tripKm = 0.0; tripEnergy = 0.0
        window.clear()
    }

    fun resetLifetime() {
        lifetimeBase = EfficiencyTotals(-tripKm, -tripEnergy)
    }

    /**
     * @param speedKmh vehicle speed
     * @param rate kW of battery power (electric, + = drawing) or L/h of fuel
     */
    fun add(t: Long, speedKmh: Double, rate: Double, electric: Boolean, estimated: Boolean): Efficiency {
        val dt = if (lastT == 0L) 0.0 else (t - lastT) / 1000.0
        lastT = t
        // Ignore gaps (adapter dropped, app paused): don't invent distance or energy across them.
        if (dt in 0.0..3.0) {
            val km = speedKmh * dt / 3600.0
            // Negative power while standing still is charging, not regen: it must not count as
            // energy "saved" (an hour on a DC charger made the trip and long-term averages N/A).
            val energy = if (speedKmh < 1.0 && rate < 0.0) 0.0 else rate * dt / 3600.0
            tripKm += km; tripEnergy += energy
            window.addLast(Triple(t, km, energy))
        }
        while (window.isNotEmpty() && t - window.first().first > WINDOW_MS) window.removeFirst()
        val wKm = window.sumOf { it.second }
        val wEnergy = window.sumOf { it.third }
        val recovering = speedKmh > 3 && rate <= 0.0
        val instant = when {
            speedKmh < 3 || wKm < 0.005 -> null
            wEnergy <= 0.0 -> null
            else -> (wKm / wEnergy).coerceAtMost(MAX)
        }
        val life = lifetimeTotals
        return Efficiency(
            electric = electric,
            instant = instant,
            recovering = recovering,
            trip = ratio(tripKm, tripEnergy),
            tripKm = tripKm,
            lifetime = ratio(life.km, life.energy),
            lifetimeKm = life.km,
            estimated = estimated,
            charging = electric && speedKmh < 1.0 && rate < -0.5,
        )
    }

    private fun ratio(km: Double, energy: Double) = if (km < 0.1 || energy <= 0.0) null else (km / energy).coerceAtMost(MAX)

    companion object {
        const val WINDOW_MS = 4_000L
        /** Caps silly values while coasting downhill (km per kWh or km per L). */
        const val MAX = 99.0

        /** Gasoline: air–fuel 14.7:1, 745 g per litre. MAF in g/s → L/h. */
        fun fuelLphFromMaf(gPerS: Double): Double = gPerS * 3600.0 / (14.7 * 745.0)
    }
}
