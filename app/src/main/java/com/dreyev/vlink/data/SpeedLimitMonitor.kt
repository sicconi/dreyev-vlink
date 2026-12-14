package com.dreyev.vlink.data

import com.dreyev.vlink.BuildConfig
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.SpeedLimit
import com.dreyev.vlink.obd.SpeedLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Posted speed limits from OpenStreetMap. Once a second it matches the GPS fix to a road and puts
 * the limit in the vehicle state (speed gauge sign, average speed check, assistant). The map is
 * fetched in ~2 km tiles from the public Overpass API (only while driving, a tile a few seconds
 * apart at most), and kept on the phone for 30 days, so a usual route is downloaded once a month.
 * Map data © OpenStreetMap contributors (ODbL).
 */
class SpeedLimitMonitor(private val app: VLinkApp, scope: CoroutineScope) {
    private val limits = SpeedLimits()
    private val dir = File(app.cacheDir, "osm-limits").apply { mkdirs() }
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    private val queue = Channel<Long>(Channel.UNLIMITED)
    private val queued = HashSet<Long>()
    /** Tile -> earliest time to try again after a failed download. */
    private val retryAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private var lastFixMs = 0L
    private var lastLimit: SpeedLimit? = null

    init {
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                try { tick(System.currentTimeMillis()) } catch (e: Exception) { AppLog.error("speed limit", e) }
                delay(1_000)
            }
        }
        scope.launch(Dispatchers.IO) {
            for (key in queue) {
                try { load(key) } catch (e: Exception) { AppLog.error("speed limit tile", e) }
                synchronized(queued) { queued.remove(key) }
            }
        }
    }

    private fun tick(now: Long) {
        val on = app.settings.value.speedLimits
        val gps = app.store.state.value.gps
        if (!on || gps == null || now - gps.timeMs > 5_000 || gps.timeMs == lastFixMs) {
            if ((!on || gps == null || now - (gps?.timeMs ?: 0) > 15_000) && app.store.state.value.speedLimit != null) publish(null, now)
            return
        }
        lastFixMs = gps.timeMs
        val g = gps.value
        val kmh = g.speedKmh ?: 0.0
        for (key in limits.neededTiles(g.lat, g.lon, g.headingDeg)) want(key, now, moving = kmh > 5)
        val l = synchronized(limits) { limits.update(now, g.lat, g.lon, g.headingDeg, kmh) }
        publish(l, now)
    }

    private fun publish(l: SpeedLimit?, now: Long) {
        if (l?.wayId != lastLimit?.wayId || l?.kmh != lastLimit?.kmh) {
            AppLog.event("speed limit: " + (l?.let { "${it.signValue} ${if (it.mph) "mph" else "km/h"}" + (it.road?.let { r -> " ($r)" } ?: "") + " way ${it.wayId}" } ?: "none"))
            lastLimit = l
        }
        app.store.update { it.copy(speedLimit = l?.let { v -> Reading(v, Source.PHONE, "OSM", now) }) }
    }

    private fun want(key: Long, now: Long, moving: Boolean) {
        if (synchronized(limits) { limits.hasTile(key) }) return
        if ((retryAt[key] ?: 0L) > now) return
        // Download only when moving, unless the tile is already on the phone.
        if (!moving && !file(key).exists()) return
        synchronized(queued) { if (!queued.add(key)) return }
        queue.trySend(key)
    }

    private fun file(key: Long) = File(dir, "$key.json")

    private suspend fun load(key: Long) {
        val f = file(key)
        var json: String? = null
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < CACHE_MS) json = withContext(Dispatchers.IO) { f.readText() }
        if (json == null) {
            json = download(key)
            if (json == null) {
                retryAt[key] = System.currentTimeMillis() + RETRY_MS
                return
            }
            f.writeText(json)
            pruneCache()
            delay(GAP_MS)
        }
        val roads = SpeedLimits.parseOverpass(json)
        synchronized(limits) { limits.addTile(key, roads) }
    }

    private fun download(key: Long): String? {
        val q = SpeedLimits.overpassQuery(key)
        for (url in ENDPOINTS) {
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", "dreyev-VLink/${BuildConfig.VERSION_NAME} (Android)")
                    .post(FormBody.Builder().add("data", q).build()).build()
                http.newCall(req).execute().use { r ->
                    val body = r.body?.string()
                    if (r.isSuccessful && body != null && body.contains("\"elements\"")) {
                        AppLog.event("speed limit: map tile $key from ${url.substringAfter("//").substringBefore('/')}, ${body.length / 1024} KB in ${System.currentTimeMillis() - t0} ms")
                        return body
                    }
                    AppLog.event("speed limit: tile $key HTTP ${r.code} from ${url.substringAfter("//").substringBefore('/')}")
                }
            } catch (e: Exception) {
                AppLog.event("speed limit: tile $key failed (${e.javaClass.simpleName}: ${e.message})")
            }
        }
        return null
    }

    private fun pruneCache() {
        val files = dir.listFiles() ?: return
        val old = System.currentTimeMillis() - CACHE_MS
        files.filter { it.lastModified() < old }.forEach { it.delete() }
        val left = files.filter { it.exists() }.sortedBy { it.lastModified() }
        var total = left.sumOf { it.length() }
        for (f in left) { if (total <= MAX_CACHE_BYTES) break; total -= f.length(); f.delete() }
    }

    companion object {
        val ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
        )
        const val CACHE_MS = 30L * 24 * 3_600_000
        const val MAX_CACHE_BYTES = 60L * 1024 * 1024
        /** Pause between downloads, to be gentle with the free servers. */
        const val GAP_MS = 2_000L
        const val RETRY_MS = 120_000L
    }
}
