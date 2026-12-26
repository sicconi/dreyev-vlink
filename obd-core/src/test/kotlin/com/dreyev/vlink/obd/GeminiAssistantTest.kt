package com.dreyev.vlink.obd

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeminiAssistantTest {
    private fun reply(vararg parts: JSONObject) = JSONObject().put("candidates", JSONArray().put(
        JSONObject().put("content", JSONObject().put("role", "model").put("parts", JSONArray(parts.toList()))))).toString()
    private fun text(t: String) = JSONObject().put("text", t)
    private fun call(name: String, args: JSONObject) = JSONObject().put("functionCall", JSONObject().put("name", name).put("args", args)).put("thoughtSignature", "sig1")

    @Test fun toolCallThenAnswer() = runTest {
        val bodies = ArrayList<String>()
        val urls = ArrayList<String>()
        val replies = ArrayDeque(listOf(
            200 to reply(call("show_page", JSONObject().put("page", "tires"))),
            200 to reply(JSONObject().put("text", "thinking...").put("thought", true), text("Showing the tires."))))
        val tools = ArrayList<String>()
        val a = GeminiAssistant("k", post = { u, b, h -> assertEquals("k", h["x-goog-api-key"]); urls += u; bodies += b; replies.removeFirst() },
            onTool = { n, args -> tools += "$n ${args.getString("page")}"; JSONObject().put("ok", true) })
        assertEquals("Showing the tires.", a.ask("show tire pressures", "Speed: 0 mph (OBD)"))
        assertEquals(listOf("show_page tires"), tools)
        assertTrue(urls[0].endsWith("${GeminiAssistant.MODELS[0]}:generateContent"))
        // Second request carries the model's call verbatim (signature) and our response.
        val contents = JSONObject(bodies[1]).getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals("sig1", contents.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"))
        val fr = contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("show_page", fr.getString("name"))
        assertTrue(fr.getJSONObject("response").getBoolean("ok"))
        assertTrue(JSONObject(bodies[0]).getJSONArray("contents").getJSONObject(0).toString().contains("Speed: 0 mph"))
    }

    @Test fun unknownModelFallsBack() = runTest {
        val urls = ArrayList<String>()
        val a = GeminiAssistant("k", post = { u, _, _ ->
            urls += u
            if (u.contains("model-a")) 404 to """{"error":{"message":"models/model-a is not found"}}""" else 200 to reply(text("Hi."))
        }, onTool = { _, _ -> JSONObject() }, models = listOf("model-a", "model-b"))
        assertEquals("Hi.", a.ask("hello", ""))
        assertEquals("model-b", a.modelName)
        assertEquals(2, urls.size)
        a.ask("again", "")
        assertEquals(3, urls.size) // remembers the working model
    }

    @Test fun busyModelGoesToTheBackForAWhile() = runTest {
        val urls = ArrayList<String>()
        var busy = true
        var t = 0L
        val a = GeminiAssistant("k", post = { u, _, _ ->
            urls += u
            if (u.contains("model-a") && busy) 503 to """{"error":{"message":"high demand"}}""" else 200 to reply(text("Hi."))
        }, onTool = { _, _ -> JSONObject() }, models = listOf("model-a", "model-b"), clock = { t })
        assertEquals("Hi.", a.ask("hello", ""))
        assertEquals("model-b", a.modelName)
        busy = false
        urls.clear()
        a.ask("again", "")
        assertEquals(1, urls.size) // model-a is skipped while it cools down
        assertTrue(urls[0].contains("model-b"))
        t += GeminiAssistant.BUSY_MS + 1
        a.ask("later", "")
        assertTrue(urls.last().contains("model-a")) // and tried first again afterwards
        assertEquals("model-a", a.modelName)
    }

    @Test fun dailyLimitIsExplained() = runTest {
        val a = GeminiAssistant("k", post = { _, _, _ -> 429 to """{"error":{"code":429,"details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}""" },
            onTool = { _, _ -> JSONObject() }, models = listOf("model-a", "model-b"))
        assertTrue(assertFailsWith<GeminiAssistant.AssistantException> { a.ask("q", "") }.message!!.contains("daily limit"))
    }

    @Test fun timeoutTriesNextModel() = runTest {
        val a = GeminiAssistant("k", post = { u, _, _ ->
            if (u.contains("model-a")) throw java.net.SocketTimeoutException("Read timed out") else 200 to reply(text("Hi."))
        }, onTool = { _, _ -> JSONObject() }, models = listOf("model-a", "model-b"))
        assertEquals("Hi.", a.ask("hello", ""))
        val b = GeminiAssistant("k", post = { _, _, _ -> throw java.net.UnknownHostException("generativelanguage.googleapis.com") },
            onTool = { _, _ -> JSONObject() }, models = listOf("model-a", "model-b"))
        assertTrue(assertFailsWith<GeminiAssistant.AssistantException> { b.ask("q", "") }.message!!.contains("Couldn't reach"))
    }

    @Test fun retriesWithoutThinking() = runTest {
        val bodies = ArrayList<String>()
        val a = GeminiAssistant("k", post = { _, b, _ ->
            bodies += b
            if (b.contains("thinkingConfig")) 400 to """{"error":{"message":"thinking_level is not supported"}}""" else 200 to reply(text("OK."))
        }, onTool = { _, _ -> JSONObject() })
        assertEquals("OK.", a.ask("q", ""))
        assertEquals(2, bodies.size)
        assertFalse(bodies[1].contains("thinkingConfig"))
    }

    @Test fun friendlyErrors() = runTest {
        val a = GeminiAssistant("k", post = { _, _, _ -> 429 to "{}" }, onTool = { _, _ -> JSONObject() })
        val e = assertFailsWith<GeminiAssistant.AssistantException> { a.ask("q", "") }
        assertTrue(e.message!!.contains("busy"))
        val b = GeminiAssistant("k", post = { _, _, _ -> 400 to """{"error":{"message":"API key not valid"}}""" }, onTool = { _, _ -> JSONObject() })
        assertTrue(assertFailsWith<GeminiAssistant.AssistantException> { b.ask("q", "") }.message!!.contains("API key"))
    }

    @Test fun toolErrorGoesBackToModel() = runTest {
        val bodies = ArrayList<String>()
        val replies = ArrayDeque(listOf(200 to reply(call("change_setting", JSONObject().put("setting", "theme").put("value", "pink"))), 200 to reply(text("Can't do pink."))))
        val a = GeminiAssistant("k", post = { _, b, _ -> bodies += b; replies.removeFirst() },
            onTool = { _, _ -> throw IllegalArgumentException("theme must be dark, light or system") })
        assertEquals("Can't do pink.", a.ask("pink theme", ""))
        assertTrue(bodies[1].contains("theme must be dark, light or system"))
    }

    @Test fun keepsOnlyRecentExchanges() = runTest {
        var last = ""
        val a = GeminiAssistant("k", post = { _, b, _ -> last = b; 200 to reply(text("A.")) }, onTool = { _, _ -> JSONObject() })
        repeat(10) { a.ask("q$it", "snap$it") }
        val contents = JSONObject(last).getJSONArray("contents")
        assertEquals(GeminiAssistant.KEEP_EXCHANGES * 2 - 1, contents.length())
        assertFalse(last.contains("snap5"))
        assertTrue(last.contains("snap9"))
        assertTrue(last.contains("snap6"))
    }

    @Test fun toolsDeclareAllPages() {
        val show = GeminiAssistant.TOOLS.getJSONObject(0)
        assertEquals("show_page", show.getString("name"))
        assertEquals(GeminiAssistant.PAGES.size, show.getJSONObject("parameters").getJSONObject("properties").getJSONObject("page").getJSONArray("enum").length())
    }
}
