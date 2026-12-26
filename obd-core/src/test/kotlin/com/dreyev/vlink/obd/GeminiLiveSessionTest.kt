package com.dreyev.vlink.obd

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The Live session against a scripted fake server. */
class GeminiLiveSessionTest {
    private class Fake(val script: (sent: JSONObject, reply: (String) -> Unit, close: (String) -> Unit) -> Unit) {
        val sent = ArrayList<JSONObject>()
        val urls = ArrayList<String>()
        fun connect(url: String, l: GeminiLive.Listener): GeminiLive.Socket {
            urls += url
            return object : GeminiLive.Socket {
                override fun send(text: String): Boolean {
                    val j = JSONObject(text); sent += j
                    script(j, { l.onMessage(it) }, { l.onClosed(1011, it) })
                    return true
                }
                override fun close() {}
            }
        }
    }

    private fun audio(bytes: Int) = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"${Base64.getEncoder().encodeToString(ByteArray(bytes))}"}}]}}}"""

    @Test
    fun answersWithAudioAndTranscript() = runBlocking {
        val fake = Fake { m, reply, _ ->
            when {
                m.has("setup") -> reply("""{"setupComplete":{}}""")
                m.has("clientContent") -> {
                    reply(audio(4800))
                    reply("""{"serverContent":{"outputTranscription":{"text":"Battery is "}}}""")
                    reply(audio(4800))
                    reply("""{"serverContent":{"outputTranscription":{"text":"at 80 percent."}}}""")
                    reply("""{"serverContent":{"turnComplete":true}}""")
                }
            }
        }
        var got = 0
        val live = GeminiLive("k", fake::connect, { _, _ -> JSONObject() })
        val r = live.ask("battery?", "SoC: 80 %") { got += it.size }
        assertEquals("Battery is at 80 percent.", r.text)
        assertEquals(9600, got)
        assertEquals("models/gemini-4-live", fake.sent[0].getJSONObject("setup").getString("model"))
        assertTrue(fake.urls.single().contains("?key=k"))
        // The session stays open: a second question doesn't set up again.
        live.ask("again", "SoC: 80 %") {}
        assertEquals(1, fake.sent.count { it.has("setup") })
    }

    @Test
    fun runsToolsAndSendsTheResultBack() = runBlocking {
        val fake = Fake { m, reply, _ ->
            when {
                m.has("setup") -> reply("""{"setupComplete":{}}""")
                m.has("clientContent") -> reply("""{"toolCall":{"functionCalls":[{"id":"c1","name":"show_page","args":{"page":"tires"}}]}}""")
                m.has("toolResponse") -> {
                    reply("""{"serverContent":{"outputTranscription":{"text":"Showing the tires."}}}""")
                    reply("""{"serverContent":{"turnComplete":true}}""")
                }
            }
        }
        val calls = ArrayList<String>()
        val live = GeminiLive("k", fake::connect, { n, a -> calls += n + ":" + a.optString("page"); JSONObject().put("ok", true) })
        val r = live.ask("show tires", "") {}
        assertEquals(listOf("show_page:tires"), calls)
        assertEquals("Showing the tires.", r.text)
        val resp = fake.sent.first { it.has("toolResponse") }.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("c1", resp.getString("id"))
        assertEquals(true, resp.getJSONObject("response").getBoolean("ok"))
    }

    @Test
    fun answerAfterToolTurnStaysWithItsQuestion() = runBlocking {
        val fake = Fake { m, reply, _ ->
            when {
                m.has("setup") -> reply("""{"setupComplete":{}}""")
                m.has("clientContent") && m.toString().contains("stop listening") -> {
                    reply("""{"serverContent":{"outputTranscription":{"text":"I can turn it off."}}}""")
                    reply("""{"toolCall":{"functionCalls":[{"id":"c1","name":"change_setting","args":{}}]}}""")
                    reply("""{"serverContent":{"turnComplete":true}}""")
                }
                m.has("toolResponse") -> {
                    reply("""{"serverContent":{"outputTranscription":{"text":" Done, it's off."}}}""")
                    reply("""{"serverContent":{"turnComplete":true}}""")
                }
                m.has("clientContent") -> {
                    reply("""{"serverContent":{"outputTranscription":{"text":"Sure."}}}""")
                    reply("""{"serverContent":{"turnComplete":true}}""")
                }
            }
        }
        val live = GeminiLive("k", fake::connect, { _, _ -> JSONObject() })
        assertEquals("I can turn it off. Done, it's off.", live.ask("stop listening", "") {}.text)
        assertEquals("Sure.", live.ask("thanks", "") {}.text)
    }

    @Test
    fun nextModelWhenTheFirstRefuses() = runBlocking {
        val fake = Fake { m, reply, close ->
            when {
                m.has("setup") && m.getJSONObject("setup").getString("model").endsWith("gemini-4-live") -> close("quota exceeded")
                m.has("setup") -> reply("""{"setupComplete":{}}""")
                m.has("clientContent") -> reply("""{"serverContent":{"turnComplete":true}}""")
            }
        }
        val live = GeminiLive("k", fake::connect, { _, _ -> JSONObject() })
        val r = live.ask("hi", "") {}
        assertEquals("gemini-3.8-live", r.model)
    }

    @Test
    fun allModelsDownFailsFastNextTime() = runBlocking {
        val fake = Fake { m, _, close -> if (m.has("setup")) close("no access") }
        val live = GeminiLive("k", fake::connect, { _, _ -> JSONObject() })
        assertFailsWith<GeminiLive.LiveException> { live.ask("hi", "") {} }
        val n = fake.urls.size
        assertFailsWith<GeminiLive.LiveException> { live.ask("hi", "") {} }
        assertEquals(n, fake.urls.size, "no new connection while down")
    }
}
