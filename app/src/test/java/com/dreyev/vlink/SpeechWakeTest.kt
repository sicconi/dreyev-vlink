package com.dreyev.vlink

import com.dreyev.vlink.data.SpeechWake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeechWakeTest {
    @Test fun phrase() {
        assertEquals("", SpeechWake.match("hey drive"))
        assertEquals("show the tires", SpeechWake.match("Hey Drive, show the tires"))
        assertEquals("what's the battery temperature", SpeechWake.match("so hey drive what's the battery temperature"))
        assertNull(SpeechWake.match("let's go for a drive"))
        assertNull(SpeechWake.match("hey driver slow down"))
        assertNull(SpeechWake.match("they drive too fast"))
    }
}
