package com.dreyev.vlink.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * "Hey Drive" through Android's on-device speech recognizer (Android 12+): it keeps transcribing on
 * the phone, without the network, and reacts when the words "Hey Drive" are heard. Whatever follows
 * in the same breath ("Hey Drive, show the tires") is passed on as the question. Main thread only.
 */
class SpeechWake(private val context: Context, private val onWake: (rest: String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var rec: SpeechRecognizer? = null
    var isRunning = false; private set
    private var heard = false
    private var failures = 0

    fun start() {
        if (isRunning) return
        isRunning = true; failures = 0
        listen()
    }

    fun stop() {
        isRunning = false
        main.removeCallbacksAndMessages(null)
        rec?.cancel(); rec?.destroy(); rec = null
    }

    private fun listen() {
        if (!isRunning) return
        heard = false
        val r = rec ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { rec = it; it.setRecognitionListener(listener) }
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3))
    }

    private fun again(delayMs: Long) { if (isRunning) main.postDelayed({ listen() }, delayMs) }

    private val listener = object : RecognitionListener {
        override fun onPartialResults(b: Bundle?) {
            // Seen early: keep listening to the end of the sentence for a command that follows.
            if (texts(b).any { match(it) != null }) heard = true
        }
        override fun onResults(b: Bundle?) {
            failures = 0
            val rest = texts(b).firstNotNullOfOrNull { match(it) }
            if (rest != null || heard) {
                AppLog.event("wake phrase heard (speech recognizer)")
                stop()
                onWake(rest ?: "")
            } else again(50)
        }
        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> again(50)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> { rec?.destroy(); rec = null; again(600) }
                else -> { failures++; rec?.destroy(); rec = null; again(minOf(30_000L, 1_000L * failures * failures)) }
            }
        }
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun texts(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

    companion object {
        private val PHRASE = Regex("""\b(hey|hi|hay|ok|okay)[\s,.!]+drive\b[\s,.!?]*""", RegexOption.IGNORE_CASE)

        /** What follows "Hey Drive" in [text] ("" if nothing), or null if the phrase isn't there. */
        fun match(text: String): String? = PHRASE.find(text)?.let { text.substring(it.range.last + 1).trim() }

        fun available(context: Context) = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    }
}
