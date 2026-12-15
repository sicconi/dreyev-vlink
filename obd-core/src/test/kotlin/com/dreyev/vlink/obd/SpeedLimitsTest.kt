package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpeedLimitsTest {
    @Test
    fun parsesMaxspeedValues() {
        val mph = assertNotNull(SpeedLimits.parseMaxspeed("55 mph"))
        assertEquals(88.51, mph.first, 0.01); assertTrue(mph.second)
        assertEquals(90.0 to false, SpeedLimits.parseMaxspeed("90"))
        assertEquals(50.0 to false, SpeedLimits.parseMaxspeed("50 km/h"))
        assertNull(SpeedLimits.parseMaxspeed("US:urban"))
        assertNull(SpeedLimits.parseMaxspeed("none"))
        assertNull(SpeedLimits.parseMaxspeed("signals"))
        assertEquals(65, SpeedLimit(SpeedLimits.parseMaxspeed("65 mph")!!.first, true, null, 1).signValue)
    }

    // A north-south highway (65 mph, one way north = drawn south->north) and, 15 m east, a
    // parallel southbound carriageway at 55 mph; an east-west street at 25 mph crosses them.
    private val json = """
        {"elements":[
          {"type":"way","id":1,"tags":{"highway":"motorway","maxspeed":"65 mph","ref":"I 95","oneway":"yes"},
           "geometry":[{"lat":40.000,"lon":-74.0000},{"lat":40.010,"lon":-74.0000}]},
          {"type":"way","id":2,"tags":{"highway":"motorway","maxspeed":"55 mph","ref":"I 95"},
           "geometry":[{"lat":40.010,"lon":-73.99982},{"lat":40.000,"lon":-73.99982}]},
          {"type":"way","id":3,"tags":{"highway":"residential","maxspeed":"25 mph","name":"Main Street"},
           "geometry":[{"lat":40.005,"lon":-74.003},{"lat":40.005,"lon":-73.997}]},
          {"type":"node","id":9,"lat":40.0,"lon":-74.0}
        ]}
    """.trimIndent()

    @Test
    fun matchesTheRoadGoingTheCarsWay() {
        val roads = SpeedLimits.parseOverpass(json)
        assertEquals(3, roads.size)
        val sl = SpeedLimits()
        sl.addTile(SpeedLimits.tileKey(40.005, -74.0), roads)
        // Northbound on the west carriageway.
        val north = assertNotNull(sl.update(0, 40.002, -74.00002, 2.0, 100.0))
        assertEquals(65, north.signValue); assertEquals("I 95", north.road)
        // Same spot heading south: the one-way northbound road doesn't fit, the southbound one does.
        val sl2 = SpeedLimits(); sl2.addTile(1, roads)
        assertEquals(55, sl2.update(0, 40.002, -73.99990, 181.0, 100.0)?.signValue)
        // Passing over the crossing street keeps the highway limit (heading doesn't fit the street).
        assertEquals(65, sl.update(1000, 40.005, -74.00002, 0.0, 100.0)?.signValue)
        // Driving east on the street: after two fixes the sign switches to 25.
        sl.update(2000, 40.005, -74.0015, 90.0, 40.0)
        assertEquals(25, sl.update(3000, 40.005, -74.0016, 90.0, 40.0)?.signValue)
        // Far from any road for a while, on downloaded map: no limit.
        sl.addTile(SpeedLimits.tileKey(40.02, -73.998), emptyList())
        sl.update(4000, 40.02, -73.998, 90.0, 40.0)
        assertNull(sl.update(20_000, 40.02, -73.998, 90.0, 40.0))
        // Driving into map not downloaded yet: the last limit stays for a while.
        val sl3 = SpeedLimits(); sl3.addTile(SpeedLimits.tileKey(40.005, -74.0), roads)
        assertEquals(65, sl3.update(0, 40.002, -74.00002, 2.0, 100.0)?.signValue)
        assertEquals(65, sl3.update(60_000, 40.3, -74.00002, 2.0, 100.0)?.signValue)
        assertNull(sl3.update(200_000, 40.3, -74.00002, 2.0, 100.0))
    }

    @Test
    fun tilesCoverTheRoadAhead() {
        val sl = SpeedLimits()
        val tiles = sl.neededTiles(40.0099, -74.0001, 0.0)
        assertTrue(SpeedLimits.tileKey(40.0099, -74.0001) in tiles)
        assertTrue(SpeedLimits.tileKey(40.0099 + 1500 / 111_320.0, -74.0001) in tiles)
        val box = SpeedLimits.tileBox(SpeedLimits.tileKey(40.0099, -74.0001))
        assertTrue(40.0099 in box[0]..box[2] && -74.0001 in box[1]..box[3])
        assertTrue(SpeedLimits.overpassQuery(SpeedLimits.tileKey(40.0, -74.0)).startsWith("[out:json]"))
    }

    @Test
    fun averageUsesTheLimitOfEachStretch() {
        val a = SectionAverage()
        a.start(0, 100.0); a.perSegment = true
        // 30 min at 100 km/h under a 100 limit, then 30 min at 100 under 80 (margin 0).
        var t = 0L
        while (t < 1_800_000) { t += 500; a.add(t, 100.0, 100.0) }
        while (t < 3_600_000) { t += 500; a.add(t, 100.0, 80.0) }
        val st = a.status(t, 80.0, 0.0)
        // the car drove 100 km in 1 h; legal pace needs 0.5 + 0.625 = 1.125 h -> 450 s too fast.
        assertEquals(450.0, st.aheadS, 2.0)
        assertEquals(100.0 / 1.125, st.thresholdKmh, 0.2)
        assertEquals(80.0, st.thresholdNowKmh, 0.01)
        assertEquals(SectionAverage.Level.OVER, st.level)
        // Same drive with one manual limit of 100: on time.
        a.perSegment = false
        assertEquals(0.0, a.status(t, 100.0, 0.0).aheadS, 2.0)
    }
}
