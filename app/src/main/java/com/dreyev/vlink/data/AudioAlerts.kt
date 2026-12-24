package com.dreyev.vlink.data

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.EngineState
import com.dreyev.vlink.obd.ManeuverEvent
import com.dreyev.vlink.obd.ManeuverType
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Sound for the warnings the driver must not miss. Each kind has its own sound; the first time
 * in a trip a few words follow, after that only the sound (Roberto, Dec 2026: the driver learns
 * the sound, and a chatty car gets annoying). Each kind can be switched off in Settings.
 * A new trip = the car switched on after being off for a minute or more.
 */
class AudioAlerts(private val app: VLinkApp) {
    enum class Kind(val tone: Int, val ms: Int, val words: String) {
        DISTRACTED(ToneGenerator.TONE_PROP_BEEP2, 400, "Eyes on the road."),
        MICROSLEEP(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1_200, "Wake up!"),
        SLEEPY(ToneGenerator.TONE_CDMA_ALERT_INCALL_LITE, 800, "Time for a break."),
        SPEED_OVER(ToneGenerator.TONE_CDMA_ABBR_ALERT, 600, "Average speed over the limit."),
        SPEED_CLOSE(ToneGenerator.TONE_PROP_ACK, 250, "Average speed near the limit."),
        /** A watch task found what the driver asked for (always followed by its own words). */
        SIGHTING(ToneGenerator.TONE_CDMA_PIP, 450, ""),
    }

    private val main = Handler(Looper.getMainLooper())
    private val spoken = HashSet<Kind>()

    init {
        app.scope.launch {
            var offSince = System.currentTimeMillis()
            var on = false
            while (isActive) {
                val now = System.currentTimeMillis()
                val e = app.store.state.value.engine?.takeIf { now - it.timeMs < 10_000 }?.value
                if (e == EngineState.ON) {
                    if (!on && now - offSince >= 60_000) synchronized(spoken) { spoken.clear() }
                    on = true
                } else if (on) { on = false; offSince = now }
                delay(5_000)
            }
        }
    }

    /** Cabin camera events: looking away too long, eyes closing / very sleepy. */
    fun driver(e: ManeuverEvent) {
        val s = app.settings.value
        when (e.type) {
            ManeuverType.DISTRACTED -> if (s.alertDistracted) play(Kind.DISTRACTED)
            ManeuverType.DROWSY -> if (s.alertDrowsy) play(if (e.driverLook?.startsWith("eyes closed") == true) Kind.MICROSLEEP else Kind.SLEEPY)
            else -> {}
        }
    }

    /** Eyes still shut after a microsleep warning: the alarm again (sound only). */
    fun stillClosed() { if (app.settings.value.alertDrowsy) play(Kind.MICROSLEEP) }

    /** Average speed check; false = sound switched off. */
    fun speed(kind: Kind): Boolean {
        if (!app.settings.value.alertSpeed) return false
        play(kind)
        return true
    }

    /** Spoken on request (e.g. the final average at Stop): always words, if speed sound is on. */
    fun say(text: String) { if (app.settings.value.alertSpeed) main.post { app.assistant.announce(text) } }

    /** A watch task matched: its tone, then what was seen. Main thread. */
    fun sighting(text: String) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
            tg.startTone(Kind.SIGHTING.tone, Kind.SIGHTING.ms)
            main.postDelayed({ try { tg.release() } catch (_: Exception) {} }, Kind.SIGHTING.ms + 300L)
        } catch (_: Exception) {}
        main.postDelayed({ app.assistant.announce(text) }, Kind.SIGHTING.ms + 150L)
        AppLog.event("alert: sighting \"$text\"")
    }

    private fun play(k: Kind) {
        val first = synchronized(spoken) { spoken.add(k) }
        main.post {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
                tg.startTone(k.tone, k.ms)
                main.postDelayed({ try { tg.release() } catch (_: Exception) {} }, k.ms + 300L)
            } catch (_: Exception) {}
            // The words only the first time this trip (skipped if the assistant is mid-conversation).
            if (first) main.postDelayed({ app.assistant.announce(k.words) }, k.ms + 150L)
        }
        AppLog.event("alert: ${k.name.lowercase()}" + if (first) " (with words)" else "")
    }
}
