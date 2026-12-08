package com.dreyev.vlink.obd

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertTrue

/** Talks to the real Gemini API; runs only with GEMINI_LIVE_TEST=1 and GEMINI_API_KEY set. */
class GeminiLiveTest {
    @Test fun realToolCallAndAnswer() = runBlocking {
        if (System.getenv("GEMINI_LIVE_TEST") != "1") return@runBlocking // uses the free daily quota: opt in
        val key = System.getenv("GEMINI_API_KEY")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        val tools = ArrayList<String>()
        val a = GeminiAssistant(key, post = { url, body, headers ->
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            code to ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "")
        }, onTool = { n, args -> tools += "$n $args"; JSONObject().put("ok", true) })
        val snap = "Units: imperial, °F\nSpeed: 0 mph (OBD 0D)\nHV battery charge (SoC): 78.5 % (MFR)\nHV battery hottest module: 81 °F (MFR)\nFront left tire pressure: 35.1 psi (MFR)"
        val a1 = a.ask("Show me the tires page and switch to the dark theme", snap)
        println("model ${a.modelName}: $a1 / tools $tools")
        assertTrue(tools.any { it.startsWith("show_page") && it.contains("tires") }, tools.toString())
        assertTrue(tools.any { it.startsWith("change_setting") && it.contains("dark") }, tools.toString())
        val a2 = a.ask("What's the battery charge and the hottest module?", snap)
        println("model ${a.modelName}: $a2")
        assertTrue(a2.contains("78") || a2.contains("79"), a2)
    }
}
