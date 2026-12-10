package com.dreyev.vlink.data

import android.content.Context
import com.dreyev.vlink.obd.Corner
import com.dreyev.vlink.obd.TpmsSensors
import com.dreyev.vlink.obd.VehicleStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers which TPMS sensor ID was at each wheel. When the car reports all four IDs and they differ
 * from the saved ones, it records what changed (wheels swapped or rotated, sensor replaced) and
 * saves the new layout. Kept in SharedPreferences "tpms".
 */
class TpmsTracker(context: Context, store: VehicleStore, scope: CoroutineScope) {
    data class Event(val timeMs: Long, val text: String)
    data class Info(val ids: Map<Corner, Long> = emptyMap(), val sinceMs: Long = 0, val events: List<Event> = emptyList())

    private val prefs = context.getSharedPreferences("tpms", Context.MODE_PRIVATE)
    private val _info = MutableStateFlow(load())
    val info: StateFlow<Info> = _info

    init {
        scope.launch {
            store.state.map { s -> Corner.entries.mapNotNull { c -> s.tires[c]?.sensorId?.value?.let { c to it } }.toMap() }
                .distinctUntilChanged()
                .collect { now -> if (now.size == 4) seen(now) }
        }
    }

    private fun seen(now: Map<Corner, Long>) {
        val cur = _info.value
        if (cur.ids == now) return
        val t = System.currentTimeMillis()
        val events = if (cur.ids.size == 4) {
            val text = TpmsSensors.describe(TpmsSensors.compare(cur.ids, now))
            AppLog.event("tpms: $text (" + Corner.entries.joinToString(" ") { "${it.short}=${TpmsSensors.hex(now.getValue(it))}" } + ")")
            (cur.events + Event(t, text)).takeLast(10)
        } else {
            AppLog.event("tpms: first sensor IDs " + Corner.entries.joinToString(" ") { "${it.short}=${TpmsSensors.hex(now.getValue(it))}" })
            cur.events
        }
        val info = Info(now, t, events)
        _info.value = info
        save(info)
    }

    private fun load(): Info = try {
        val ids = Corner.entries.mapNotNull { c -> prefs.getLong(c.short, 0L).takeIf { it != 0L }?.let { c to it } }.toMap()
        val ev = JSONArray(prefs.getString("events", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { Event(it.getLong("t"), it.getString("text")) } }
        Info(ids, prefs.getLong("since", 0L), ev)
    } catch (_: Exception) { Info() }

    private fun save(i: Info) {
        prefs.edit().apply {
            Corner.entries.forEach { c -> putLong(c.short, i.ids[c] ?: 0L) }
            putLong("since", i.sinceMs)
            putString("events", JSONArray(i.events.map { JSONObject().put("t", it.timeMs).put("text", it.text) }).toString())
        }.apply()
    }
}
