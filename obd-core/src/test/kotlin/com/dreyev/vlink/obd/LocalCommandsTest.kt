package com.dreyev.vlink.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalCommandsTest {
    private fun tool(s: String) = LocalCommands.parse(s)?.let { it.tool + " " + it.args.values.joinToString(",") }

    @Test fun marks() {
        for (s in listOf("Mark this moment", "mark it", "Hey Drive, mark this moment.", "Mark", "please mark this", "flag that", "mark this moment please", "Bookmark this"))
            assertEquals("mark_moment ", tool(s), s)
        assertTrue(LocalCommands.isMark("Mark this"))
        assertNull(tool("mark my words, what's the range"))
    }

    @Test fun pages() {
        assertEquals("show_page TIRES", tool("Show me the tires"))
        assertEquals("show_page TIRES", tool("can you show the tires page"))
        assertEquals("show_page MAP", tool("go to map"))
        assertEquals("show_page CAMERA", tool("Camera"))
        assertEquals("show_page VEHICLE", tool("open vehicle and gps"))
        assertEquals("show_page DYNAMICS", tool("switch to dynamics"))
    }

    @Test fun settings() {
        assertEquals("change_setting units,metric", tool("Switch to metric units"))
        assertEquals("change_setting units,imperial", tool("use miles"))
        assertEquals("change_setting temperature,C", tool("celsius"))
        assertEquals("change_setting theme,dark", tool("Use the dark theme"))
        assertEquals("change_setting path_area,on", tool("Turn on the path area"))
        assertEquals("change_setting lanes,off", tool("lanes off"))
        assertEquals("change_setting lane_lines,off", tool("hide lane lines"))
        assertEquals("change_setting satellite_map,on", tool("turn the satellite map on"))
        assertEquals("trip_recording start", tool("Start the trip log"))
        assertEquals("trip_recording stop", tool("stop recording"))
    }

    @Test fun questionsGoToGemini() {
        for (s in listOf("What's the hottest battery module?", "How are my tires?", "Is my 12 volt battery OK?", "show me the tire pressures for the last hour",
                "how many lane changes this drive", "tell me about the map", "what can you do"))
            assertNull(tool(s), s)
    }

    @Test
    fun averageSpeedCheck() {
        assertEquals("start", LocalCommands.parse("start average speed")?.args?.get("action"))
        assertEquals("stop", LocalCommands.parse("Stop the average speed check.")?.args?.get("action"))
        assertEquals("average_speed", LocalCommands.parse("end average")?.tool)
    }
}
