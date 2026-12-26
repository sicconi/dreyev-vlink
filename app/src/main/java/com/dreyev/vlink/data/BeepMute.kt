package com.dreyev.vlink.data

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Silences a speech recognizer's start tone. Phones play it on different streams (Samsung: likely
 * music), so system, notification and music are muted together for a moment. Overlapping calls
 * extend the mute; the streams come back once the last one ends. Main thread.
 */
object BeepMute {
    private val main = Handler(Looper.getMainLooper())
    private val streams = intArrayOf(AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_MUSIC)
    private var muted = false
    private val unmute = Runnable { set(audioOf ?: return@Runnable, false) }
    private var audioOf: AudioManager? = null

    fun mute(context: Context, ms: Long = 1_200) {
        val audio = audioOf ?: (context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager).also { audioOf = it }
        if (!muted) set(audio, true)
        main.removeCallbacks(unmute)
        main.postDelayed(unmute, ms)
    }

    private fun set(audio: AudioManager, mute: Boolean) {
        muted = mute
        val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (st in streams) try { audio.adjustStreamVolume(st, dir, 0) } catch (_: Exception) {}
    }
}
