package com.dreyev.vlink.obd

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/** Posted speed limit for the road the car is on, from OpenStreetMap ("maxspeed" tag). */
data class SpeedLimit(
    val kmh: Double,
    /** The sign is in mph (US roads): show the exact mph number. */
    val mph: Boolean,
    /** Road name or number, e.g. "I 95" or "Main Street" (null = unnamed). */
    val road: String?,
    /** The OSM way it came from, for the log. */
    val wayId: Long,
) {
    /** The number on the sign, in the sign's own unit. */
    val signValue: Int get() = Math.round(if (mph) kmh / 1.609344 else kmh).toInt()
}

/** One road (OSM way) of a downloaded tile. */
class OsmRoad(
    val id: Long,
    val lat: DoubleArray,
    val lon: DoubleArray,
    val highway: String,
    /** Limit both ways, and per direction when the map tags them separately (km/h). */
    val maxKmh: Double?,
    val maxFwdKmh: Double?,
    val maxBwdKmh: Double?,
    val mph: Boolean,
    /** 1 = one way along the drawing order, -1 = against it, 0 = both ways. */
    val oneway: Int,
    val name: String?,
) {
    val minLat = lat.min(); val maxLat = lat.max(); val minLon = lon.min(); val maxLon = lon.max()
}

/**
 * Speed limits from OpenStreetMap: the map is downloaded in small tiles (about 2 km) through the
 * Overpass API, and each GPS fix is matched to the nearest road that runs the way the car goes.
 * Pure logic: the app does the downloads and the disk cache.
 */
class SpeedLimits {
    private val roads = LinkedHashMap<Long, OsmRoad>()
    private val tileRoads = LinkedHashMap<Long, List<Long>>(16, 0.75f, true)
    private var current: OsmRoad? = null
    private var currentFwd = true
    private var pending: OsmRoad? = null
    private var pendingCount = 0
    private var lastMatchMs = -1L

    data class Match(val road: OsmRoad, val forward: Boolean, val distM: Double)

    fun hasTile(key: Long) = tileRoads.containsKey(key)
    val tileCount get() = tileRoads.size

    /** Adds a downloaded tile; the oldest tiles are dropped past [MAX_TILES]. */
    fun addTile(key: Long, list: List<OsmRoad>) {
        tileRoads[key] = list.map { it.id }
        for (r in list) roads[r.id] = r
        while (tileRoads.size > MAX_TILES) {
            val old = tileRoads.keys.first()
            tileRoads.remove(old)
            val keep = tileRoads.values.flatten().toHashSet()
            roads.keys.retainAll(keep)
        }
    }

    /** Tiles that should be loaded for a fix: the one under the car, close neighbors, and the one ahead. */
    fun neededTiles(lat: Double, lon: Double, headingDeg: Double?): List<Long> {
        val out = LinkedHashSet<Long>()
        out += tileKey(lat, lon)
        val mLat = 1 / 111_320.0
        val mLon = 1 / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.2))
        for (dy in listOf(-EDGE_M, EDGE_M)) for (dx in listOf(-EDGE_M, EDGE_M)) out += tileKey(lat + dy * mLat, lon + dx * mLon)
        if (headingDeg != null) {
            val a = Math.toRadians(headingDeg)
            for (d in listOf(AHEAD_M / 3, AHEAD_M * 2 / 3, AHEAD_M)) out += tileKey(lat + d * cos(a) * mLat, lon + d * Math.sin(a) * mLon)
        }
        return out.toList()
    }

    /**
     * The limit for this fix, or null when no road with a known limit matches. A switch to another
     * road needs two fixes in a row, so a crossing or a parallel ramp doesn't flicker the sign.
     */
    fun update(t: Long, lat: Double, lon: Double, headingDeg: Double?, speedKmh: Double?): SpeedLimit? {
        val best = match(lat, lon, headingDeg?.takeIf { (speedKmh ?: 0.0) >= HEADING_MIN_KMH })
        val cur = current
        if (best == null) {
            // Map not downloaded here yet: keep the last limit (up to [HOLD_UNLOADED_MS]) rather than
            // drop it; only a loaded map with no road here says "no limit".
            val loaded = hasTile(tileKey(lat, lon))
            val wait = if (loaded) LOSE_MS else HOLD_UNLOADED_MS
            if (cur != null && t - lastMatchMs > wait) { current = null; pending = null }
        } else {
            lastMatchMs = t
            when {
                cur == null || best.road.id == cur.id -> { current = best.road; currentFwd = best.forward; pending = null }
                else -> {
                    // Still on the current road (within the margin)? Keep it.
                    val stay = matchRoad(cur, lat, lon, headingDeg?.takeIf { (speedKmh ?: 0.0) >= HEADING_MIN_KMH })
                    if (stay != null && score(stay, lat, lon, headingDeg) <= score(best, lat, lon, headingDeg) + STAY_M) {
                        currentFwd = stay.forward; pending = null
                    } else if (pending?.id == best.road.id && ++pendingCount >= SWITCH_FIXES) {
                        current = best.road; currentFwd = best.forward; pending = null
                    } else if (pending?.id != best.road.id) { pending = best.road; pendingCount = 1 }
                }
            }
        }
        val r = current ?: return null
        val kmh = (if (currentFwd) r.maxFwdKmh else r.maxBwdKmh) ?: r.maxKmh ?: return null
        return SpeedLimit(kmh, r.mph, r.name, r.id)
    }

    fun reset() { current = null; pending = null }

    private fun score(m: Match, lat: Double, lon: Double, heading: Double?) = m.distM

    /** Nearest road within [MAX_DIST_M] that runs the way the car goes (any direction when heading is null). */
    fun match(lat: Double, lon: Double, headingDeg: Double?): Match? {
        var best: Match? = null
        val pad = MAX_DIST_M / 111_320.0 * 2
        for (r in roads.values) {
            if (lat < r.minLat - pad || lat > r.maxLat + pad || lon < r.minLon - pad * 1.5 || lon > r.maxLon + pad * 1.5) continue
            val m = matchRoad(r, lat, lon, headingDeg) ?: continue
            if (best == null || m.distM + rank(r) < best.distM + rank(best.road)) best = m
        }
        return best
    }

    /** Small preference for bigger roads when two are about as close (a highway over a side street). */
    private fun rank(r: OsmRoad) = when (r.highway) {
        "motorway", "trunk" -> 0.0
        "primary", "secondary", "motorway_link", "trunk_link" -> 1.5
        else -> 3.0
    }

    private fun matchRoad(r: OsmRoad, lat: Double, lon: Double, headingDeg: Double?): Match? {
        val kx = 111_320.0 * cos(Math.toRadians(lat)); val ky = 110_540.0
        var bestD = Double.MAX_VALUE; var bestFwd = true
        for (i in 0 until r.lat.size - 1) {
            val ax = (r.lon[i] - lon) * kx; val ay = (r.lat[i] - lat) * ky
            val bx = (r.lon[i + 1] - lon) * kx; val by = (r.lat[i + 1] - lat) * ky
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val u = if (len2 < 1e-6) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + u * dx; val py = ay + u * dy
            val d = sqrt(px * px + py * py)
            if (d >= bestD || d > MAX_DIST_M) continue
            var fwd = true
            if (headingDeg != null && len2 >= 1e-6) {
                val bearing = Math.toDegrees(atan2(dx, dy))
                val diff = angleDiff(headingDeg, bearing)
                fwd = diff <= 90
                val off = if (fwd) diff else 180 - diff
                if (off > MAX_ANGLE_DEG) continue
                if (r.oneway == 1 && !fwd || r.oneway == -1 && fwd) continue
            }
            bestD = d; bestFwd = fwd
        }
        return if (bestD <= MAX_DIST_M) Match(r, bestFwd, bestD) else null
    }

    companion object {
        const val TILE_DEG = 0.05
        const val MAX_TILES = 60
        /** Load the neighbor tile when the car is this close to a tile edge. */
        const val EDGE_M = 1_000.0
        /** ... and the tiles up to this far ahead. */
        const val AHEAD_M = 3_000.0
        const val MAX_DIST_M = 25.0
        const val MAX_ANGLE_DEG = 40.0
        const val HEADING_MIN_KMH = 8.0
        const val STAY_M = 6.0
        const val SWITCH_FIXES = 2
        /** No road for this long: no limit shown. */
        const val LOSE_MS = 8_000L
        /** ... unless the map isn't downloaded there yet: the last limit is kept this long. */
        const val HOLD_UNLOADED_MS = 120_000L

        /** Main roads always (so the car is matched to the right one); smaller ones only with a limit. */
        const val ROAD_CLASSES = "motorway|trunk|primary|secondary|tertiary|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link"

        fun tileKey(lat: Double, lon: Double): Long {
            val y = floor((lat + 90) / TILE_DEG).toLong(); val x = floor((lon + 180) / TILE_DEG).toLong()
            return y * 100_000 + x
        }

        /** South, west, north, east of a tile. */
        fun tileBox(key: Long): DoubleArray {
            val y = key / 100_000; val x = key % 100_000
            val s = y * TILE_DEG - 90; val w = x * TILE_DEG - 180
            return doubleArrayOf(s, w, s + TILE_DEG, w + TILE_DEG)
        }

        /** Overpass QL for one tile: drivable roads with their tags and shapes. */
        fun overpassQuery(key: Long): String {
            val b = tileBox(key).joinToString(",") { "%.5f".format(java.util.Locale.US, it) }
            return "[out:json][timeout:60];(way[\"highway\"~\"^($ROAD_CLASSES)$\"]($b);way[\"highway\"][\"maxspeed\"]($b););out tags geom qt;"
        }

        /** Roads from an Overpass JSON answer. */
        fun parseOverpass(json: String): List<OsmRoad> {
            val els = JSONObject(json).optJSONArray("elements") ?: return emptyList()
            val out = ArrayList<OsmRoad>(els.length())
            for (i in 0 until els.length()) {
                val e = els.getJSONObject(i)
                if (e.optString("type") != "way") continue
                val geom = e.optJSONArray("geometry") ?: continue
                if (geom.length() < 2) continue
                val tags = e.optJSONObject("tags") ?: continue
                val lat = DoubleArray(geom.length()); val lon = DoubleArray(geom.length())
                var ok = true
                for (j in 0 until geom.length()) {
                    val p = geom.optJSONObject(j)
                    if (p == null) { ok = false; break }
                    lat[j] = p.getDouble("lat"); lon[j] = p.getDouble("lon")
                }
                if (!ok) continue
                val all = parseMaxspeed(tags.optString("maxspeed", ""))
                val fwd = parseMaxspeed(tags.optString("maxspeed:forward", ""))
                val bwd = parseMaxspeed(tags.optString("maxspeed:backward", ""))
                val highway = tags.optString("highway")
                val oneway = when (tags.optString("oneway")) {
                    "yes", "true", "1" -> 1
                    "-1", "reverse" -> -1
                    "no", "false", "0" -> 0
                    else -> if (highway == "motorway" || tags.optString("junction") == "roundabout") 1 else 0
                }
                val name = tags.optString("ref").ifBlank { tags.optString("name") }.ifBlank { null }
                out += OsmRoad(
                    e.getLong("id"), lat, lon, highway,
                    all?.first, fwd?.first, bwd?.first,
                    mph = (all ?: fwd ?: bwd)?.second ?: false,
                    oneway = oneway, name = name,
                )
            }
            return out
        }

        /**
         * An OSM maxspeed value in km/h, with whether it was given in mph: "55 mph" -> (88.5, true),
         * "90" -> (90, false). Zone codes ("US:urban"), "none", "signals", "walk" -> null.
         */
        fun parseMaxspeed(v: String): Pair<Double, Boolean>? {
            val s = v.trim().lowercase().substringBefore(';')
            val m = Regex("^(\\d+(?:\\.\\d+)?)\\s*(mph|km/h|kmh|kph)?$").find(s) ?: return null
            val n = m.groupValues[1].toDoubleOrNull() ?: return null
            if (n <= 0 || n > 200) return null
            val mph = m.groupValues[2] == "mph"
            return (if (mph) n * 1.609344 else n) to mph
        }

        /** 0..180 between two bearings. */
        fun angleDiff(a: Double, b: Double): Double {
            val d = abs(((a - b) % 360 + 540) % 360 - 180)
            return d
        }
    }
}
