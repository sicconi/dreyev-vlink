package com.dreyev.vlink.data

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.ManeuverEvent
import com.dreyev.vlink.obd.ManeuverType

/**
 * Sound for the warnings the driver must not miss: a tone (heard even while the assistant is
 * talking) and a few spoken words. Each kind can be switched off in Settings.
 */
class AudioAlerts(private val app: VLinkApp) {
    private val main = Handler(Looper.getMainLooper())

    /** Cabin camera events: looking away too long, eyes closing / very sleepy. */
    fun driver(e: ManeuverEvent) {
        val s = app.settings.value
        when (e.type) {
            ManeuverType.DISTRACTED -> if (s.alertDistracted) alert(ToneGenerator.TONE_PROP_BEEP2, 300, "Eyes on the road.")
            ManeuverType.DROWSY -> if (s.alertDrowsy) {
                val microsleep = e.driverLook?.startsWith("eyes closed") == true
                alert(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 900, if (microsleep) "Wake up! Your eyes were closing." else "You seem very sleepy. Time for a break.")
            }
            else -> {}
        }
    }

    /** Average speed check; false = switched off. */
    fun speed(text: String): Boolean {
        if (!app.settings.value.alertSpeed) return false
        alert(ToneGenerator.TONE_PROP_ACK, 200, text)
        return true
    }

    private fun alert(tone: Int, ms: Int, words: String) {
        main.post {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
                tg.startTone(tone, ms)
                main.postDelayed({ try { tg.release() } catch (_: Exception) {} }, ms + 300L)
            } catch (_: Exception) {}
            // Words after the tone; skipped if the assistant is mid-conversation.
            main.postDelayed({ app.assistant.announce(words) }, ms + 150L)
        }
        AppLog.event("alert: $words")
    }
}
