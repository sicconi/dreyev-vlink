package com.dreyev.vlink

import com.dreyev.vlink.data.AppSettings
import com.dreyev.vlink.data.Edition
import com.dreyev.vlink.ui.VoiceExamples
import com.dreyev.vlink.obd.LocalCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/** What the public app must not have. The bundle itself is checked by :app:releaseBoth. */
class PublicEditionTest {
    @Test fun noTestingOnlyParts() {
        assertEquals("", BuildConfig.GEMINI_API_KEY)
        assertFalse(Edition.gemini || Edition.laneModel || Edition.voiceModel)
    }

    @Test fun microphoneAndLanesAreOptIn() {
        assertFalse(AppSettings().wakeWord)
        assertFalse(AppSettings().visionLanes)
    }

    /** Without Gemini, every suggestion must be something the phone can do itself. */
    @Test fun voiceExamplesWorkOnThePhone() {
        for (e in VoiceExamples) assertNotNull(e, LocalCommands.parse(e))
    }
}
