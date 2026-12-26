package com.dreyev.vlink.obd

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SceneWatchTest {
    private var now = 1_000_000L
    private val w = SceneWatch { now }

    @Test fun phoneDetectorTakesPlainObjects() {
        assertEquals(LocalTarget(setOf("truck"), null), SceneWatch.localTarget("a truck"))
        assertEquals(LocalTarget(setOf("person"), -1), SceneWatch.localTarget("a pedestrian on the right"))
        assertEquals(LocalTarget(setOf("stop sign"), null), SceneWatch.localTarget("the stop sign ahead"))
        assertEquals(LocalTarget(setOf("bicycle"), 1), SceneWatch.localTarget("cyclists on the left side"))
        // Any detail the detector can't judge goes to Gemini.
        assertNull(SceneWatch.localTarget("a large blue building on the right"))
        assertNull(SceneWatch.localTarget("a red truck"))
        assertNull(SceneWatch.localTarget("a gas station"))
        val right = SceneWatch.localTarget("a bus on the right")!!
        assertTrue(right.matches("bus", 0.8f)); assertFalse(right.matches("bus", 0.2f)); assertFalse(right.matches("car", 0.8f))
    }

    @Test fun atMostThreeAndTenMinutes() {
        repeat(3) { assertIs<SceneWatch.Added.Ok>(w.add("thing $it", false, WatchCamera.ROAD)) }
        assertIs<SceneWatch.Added.Refused>(w.add("one more", false, WatchCamera.ROAD))
        now += SceneWatch.DURATION_MS - 1
        assertTrue(w.expire().isEmpty())
        now += 1
        assertEquals(3, w.expire().size)
        assertTrue(w.tasks.isEmpty())
    }

    @Test fun firstMatchEndsEveryKeepsGoing() {
        val once = (w.add("blue building", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        val every = (w.add("gas station", true, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        assertTrue(w.matched(once.id))
        assertFalse(w.matched(once.id))                         // gone
        assertTrue(w.matched(every.id))
        now += 5_000; assertFalse(w.matched(every.id))          // same station, next frames
        now += SceneWatch.EVERY_GAP_MS; assertTrue(w.matched(every.id))
        assertEquals(2, w.tasks.single().matches)
    }

    @Test fun stopByNameOrAll() {
        w.add("large blue building", false, WatchCamera.ROAD); w.add("a truck", false, WatchCamera.ROAD)
        assertEquals("large blue building", w.stop("blue building").single().what)
        assertEquals(1, w.tasks.size)
        assertEquals(1, w.stop(null).size)
        assertTrue(w.tasks.isEmpty())
        val truck = (w.add("a truck", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        assertNotNull(truck.local)
        val bld = (w.add("blue building", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        assertEquals(listOf(bld), w.remote(WatchCamera.ROAD))
    }

    @Test fun readsGeminiAnswer() {
        val a = (w.add("large blue building on the right", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        val b = (w.add("gas station", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        val text = """{"items":[{"id":${a.id},"visible":true,"confidence":0.9,"where":"right side, ahead","box_2d":[200,600,700,950],"note":"blue glass office"},
            {"id":${b.id},"visible":true,"confidence":0.3},{"id":99,"visible":true}]}"""
        val hits = SceneWatch.parse(text, w.tasks)
        assertEquals(1, hits.size)
        assertEquals(a.id, hits[0].task.id)
        assertEquals(0.6f, hits[0].box!![1], 1e-6f)
        assertEquals("Large blue building on the right.", SceneWatch.alertText(hits[0]))   // side not said twice
        assertTrue(SceneWatch.parse("not json", w.tasks).isEmpty())
        assertTrue(SceneWatch.prompt(w.tasks, false).contains("Item ${b.id}: gas station"))
    }

    @Test fun delayEstimate() {
        assertEquals(3.1, SceneWatch.delayS(2_000, 1_500, local = false), 1e-9)
        assertEquals(0.6, SceneWatch.delayS(2_000, 1_500, local = true), 1e-9)
    }

    @Test fun visionRequestsAndFallback() = runBlocking {
        val bodies = ArrayList<Pair<String, JSONObject>>()
        var refuseMedia = true
        val v = GeminiVision("k", { url, body, _ ->
            val j = JSONObject(body); bodies += url to j
            if (refuseMedia && j.optJSONObject("generationConfig")?.has("mediaResolution") == true) 400 to """{"error":{"message":"mediaResolution not supported"}}"""
            else 200 to """{"candidates":[{"content":{"parts":[{"text":"{\"items\":[{\"id\":1,\"visible\":true,\"where\":\"left side\"}]}"}]}}]}"""
        })
        val t = (w.add("a red barn", false, WatchCamera.ROAD) as SceneWatch.Added.Ok).task
        val hits = v.check(listOf(t), byteArrayOf(1, 2, 3), cabin = false)
        assertEquals("left side", hits.single().where)
        assertEquals(2, bodies.size)                                    // retried without the setting
        assertTrue(bodies[0].first.contains(GeminiVision.CHECK_MODELS[0]))
        val req = bodies[1].second
        assertEquals("AQID", req.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData").getString("data"))
        assertEquals("application/json", req.getJSONObject("generationConfig").getString("responseMimeType"))
        // A question with pictures from the last seconds: labeled by age, in order.
        refuseMedia = false
        v.ask("what was that sign?", listOf(GeminiVision.Frame(byteArrayOf(1), 4.0), GeminiVision.Frame(byteArrayOf(2), 0.0)), cabin = false)
        val parts = bodies.last().second.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertTrue(parts.getJSONObject(1).getString("text").startsWith("4 seconds ago"))
        assertEquals("Now:", parts.getJSONObject(3).getString("text"))
    }

    @Test fun stopWatchingIsLocal() {
        for (s in listOf("stop watching", "Hey Drive, stop watching", "cancel the watches", "stop looking"))
            assertEquals("stop_watching", LocalCommands.parse(s)?.tool, s)
        assertNull(LocalCommands.parse("stop watching for the blue building"))   // a specific one: Gemini picks it
    }
}
