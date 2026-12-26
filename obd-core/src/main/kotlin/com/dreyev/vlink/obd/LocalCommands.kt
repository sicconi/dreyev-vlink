package com.dreyev.vlink.obd

/**
 * Simple spoken commands handled on the phone, without asking Gemini: page switches, on/off
 * settings, units, theme, trip log and "mark this moment". Anything that sounds like a question, or
 * doesn't match exactly, returns null and goes to Gemini. Same tool names and arguments as
 * [GeminiAssistant], so the app runs both the same way.
 */
object LocalCommands {
    data class Command(val tool: String, val args: Map<String, String>, val reply: String)

    private val FILLER = Regex("""^(?:(?:hey|hi|ok|okay)\s+drive\s*|please\s+|can you\s+|could you\s+|would you\s+|i want to\s+|i'd like to\s+|let's\s+|now\s+|and\s+)+""")
    private val QUESTION = Regex("""^(what|what's|whats|how|why|is|are|does|do|did|which|when|where|who|should|will|tell|explain|was|were|has|have)\b""")

    private val PAGES = linkedMapOf(
        "drive" to "DRIVE", "dynamics" to "DYNAMICS", "g force" to "DYNAMICS", "tires" to "TIRES", "tyres" to "TIRES", "tire" to "TIRES",
        "vehicle" to "VEHICLE", "gps" to "VEHICLE", "vehicle and gps" to "VEHICLE", "map" to "MAP", "camera" to "CAMERA",
    )
    private val PAGE_TITLES = mapOf("DRIVE" to "Drive", "DYNAMICS" to "Dynamics", "TIRES" to "Tires", "VEHICLE" to "Vehicle & GPS", "MAP" to "Map", "CAMERA" to "Camera")

    /** Spoken names of on/off settings -> (setting, label). Longer names first. */
    private val SWITCHES = listOf(
        "lane lines" to ("lane_lines" to "Lane lines"), "lane fill" to ("lane_fill" to "Lane fill"),
        "path area" to ("path_area" to "Path area"), "path" to ("path_area" to "Path area"),
        "lanes gpu" to ("lanes_gpu" to "Lanes on GPU"), "lane gpu" to ("lanes_gpu" to "Lanes on GPU"), "gpu" to ("lanes_gpu" to "Lanes on GPU"),
        "lane detection" to ("lanes" to "Lanes"), "lanes" to ("lanes" to "Lanes"),
        "accurate detector" to ("accurate_detector" to "Accurate detector"), "accurate mode" to ("accurate_detector" to "Accurate detector"),
        "event clips" to ("event_clips" to "Event clips"), "clips" to ("event_clips" to "Event clips"),
        "satellite map" to ("satellite_map" to "Satellite map"), "satellite view" to ("satellite_map" to "Satellite map"), "satellite" to ("satellite_map" to "Satellite map"),
        "keep screen on" to ("keep_screen_on" to "Keep screen on"), "keep the screen on" to ("keep_screen_on" to "Keep screen on"),
    )

    private val MARK = Regex("""^(?:mark|flag|bookmark|tag|remember|save|note)(?:\s+(?:this|that|it|the|a|now|here|right|moment|spot|event|time|point|please))*$""")

    fun normalize(text: String): String = text.lowercase()
        .replace('’', '\'').replace(Regex("""[^\p{L}\p{N}'\s]"""), " ").replace(Regex("""\s+"""), " ").trim()
        .replace(FILLER, "").replace(Regex("""\s+please$"""), "").trim()

    /** True when [text] is "mark this moment" or similar (checked on partial results too: it is time-sensitive). */
    fun isMark(text: String) = MARK.matches(normalize(text)) && normalize(text) !in setOf("save", "note", "tag", "remember")

    fun parse(text: String): Command? {
        val t = normalize(text)
        if (t.isEmpty() || t.split(' ').size > 8 || QUESTION.containsMatchIn(t)) return null
        if (isMark(t)) return Command("mark_moment", emptyMap(), "Marked.")
        // Watch tasks: "stop watching", "cancel the watches", "stop looking" (all of them).
        if (Regex("""^(?:stop|cancel|end|quit)(?: all)?(?: the)? (?:watching|watches|watch|looking)(?: for everything| for anything| everything)?$""").matches(t))
            return Command("stop_watching", emptyMap(), "Stopped watching.")

        // Pages: "show (me) (the) tires (page)", "go to map", or just "tires".
        Regex("""^(?:(?:show|open|go to|switch to|display|bring up|take me to|back to|go back to)(?: me)?(?: the)?\s+)?(.+?)(?:\s+(?:page|tab|screen|view))?$""").matchEntire(t)?.let { m ->
            PAGES[m.groupValues[1]]?.let { return Command("show_page", mapOf("page" to it), PAGE_TITLES[it] + ".") }
        }

        // Trip log.
        Regex("""^(start|begin|stop|end|pause)(?: the)?(?: trip)? (?:log|logging|recording)$|^(start|stop) (?:recording|logging)(?: the trip)?$""").matchEntire(t)?.let { m ->
            val v = (m.groupValues[1].ifEmpty { m.groupValues[2] })
            val start = v == "start" || v == "begin"
            return Command("trip_recording", mapOf("action" to if (start) "start" else "stop"), if (start) "Trip log started." else "Trip log stopped.")
        }

        // Average speed check (section cameras): "start average speed", "stop the average".
        Regex("""^(start|begin|stop|end|finish)(?: the)? (?:average speed|average|speed average|section)(?: check| camera| timer)?$""").matchEntire(t)?.let { m ->
            val start = m.groupValues[1] == "start" || m.groupValues[1] == "begin"
            return Command("average_speed", mapOf("action" to if (start) "start" else "stop"), if (start) "Average speed check started." else "Average speed check stopped.")
        }

        val verb = """(?:(?:switch|change|set|go|use|make it|put it)(?: to| it to| the units to| units to)?\s+)?"""
        Regex("""^$verb(metric|imperial|us|kilometers|kilometres|miles)(?: units| system)?$""").matchEntire(t)?.let { m ->
            val metric = m.groupValues[1] in setOf("metric", "kilometers", "kilometres")
            return Command("change_setting", mapOf("setting" to "units", "value" to if (metric) "metric" else "imperial"), if (metric) "Metric units." else "Imperial units.")
        }
        Regex("""^$verb(?:degrees )?(celsius|centigrade|fahrenheit)(?: degrees)?$""").matchEntire(t)?.let { m ->
            val c = m.groupValues[1] != "fahrenheit"
            return Command("change_setting", mapOf("setting" to "temperature", "value" to if (c) "C" else "F"), if (c) "Celsius." else "Fahrenheit.")
        }
        Regex("""^$verb(?:the )?(dark|light|system|night|day)(?: theme| mode)$|^(?:use|switch to|set) (?:the )?(dark|light|system)(?: theme| mode)?$""").matchEntire(t)?.let { m ->
            val v = when (m.groupValues[1].ifEmpty { m.groupValues[2] }) { "dark", "night" -> "dark"; "light", "day" -> "light"; else -> "system" }
            return Command("change_setting", mapOf("setting" to "theme", "value" to v), v.replaceFirstChar { it.uppercase() } + " theme.")
        }

        // On/off: "turn on the lanes", "lanes off", "hide lane lines", "enable event clips".
        val names = SWITCHES.joinToString("|") { Regex.escape(it.first) }
        val on = Regex("""^(?:(turn|switch|put) (on|off) (?:the )?($names)|(?:turn|switch|put) (?:the )?($names) (on|off)|(enable|disable|show|hide|activate|deactivate) (?:the )?($names)|(?:the )?($names) (on|off))$""").matchEntire(t)
        if (on != null) {
            val g = on.groupValues
            val (name, word) = when {
                g[1].isNotEmpty() -> g[3] to g[2]
                g[4].isNotEmpty() -> g[4] to g[5]
                g[6].isNotEmpty() -> g[7] to g[6]
                else -> g[8] to g[9]
            }
            val v = word in setOf("on", "enable", "show", "activate")
            val (setting, label) = SWITCHES.first { it.first == name }.second
            return Command("change_setting", mapOf("setting" to setting, "value" to if (v) "on" else "off"), "$label ${if (v) "on" else "off"}.")
        }
        return null
    }
}
