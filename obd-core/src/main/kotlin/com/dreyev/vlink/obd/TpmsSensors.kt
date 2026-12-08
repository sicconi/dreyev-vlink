package com.dreyev.vlink.obd

/**
 * Tracks which TPMS sensor (by the ID it transmits) sits at each wheel. Comparing the IDs with the
 * last known ones tells whether wheels were rotated or swapped (a known ID shows up at another
 * corner) or a sensor was replaced (an ID never seen before).
 */
object TpmsSensors {
    fun hex(id: Long) = String.format("%08X", id)

    /** [newId] now at [corner]; it was at [from] before, or is a new sensor when [from] is null. */
    data class Change(val corner: Corner, val newId: Long, val from: Corner?)

    /** Changes from [old] to [now]; only corners known in both are compared. */
    fun compare(old: Map<Corner, Long>, now: Map<Corner, Long>): List<Change> {
        val where = old.entries.associate { (c, id) -> id to c }
        return Corner.entries.mapNotNull { c ->
            val n = now[c] ?: return@mapNotNull null
            val o = old[c] ?: return@mapNotNull null
            if (n == o) null else Change(c, n, where[n])
        }
    }

    /** Short sentence for the Tires page and the log, e.g. "FL and RR swapped; new sensor at RL". */
    fun describe(changes: List<Change>): String {
        val parts = ArrayList<String>()
        val done = HashSet<Corner>()
        for (ch in changes) {
            if (ch.corner in done) continue
            val from = ch.from
            if (from == null) { parts += "new sensor at ${ch.corner.short}"; done += ch.corner; continue }
            val back = changes.firstOrNull { it.corner == from && it.from == ch.corner }
            if (back != null) { parts += "${ch.corner.short} and ${from.short} swapped"; done += ch.corner; done += from }
            else { parts += "${from.short} sensor moved to ${ch.corner.short}"; done += ch.corner }
        }
        return parts.joinToString("; ").replaceFirstChar { it.uppercase() }
    }
}
