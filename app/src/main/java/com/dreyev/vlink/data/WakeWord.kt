package com.dreyev.vlink.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Quiet on-device "Hey Drive" (openWakeWord pipeline + a classifier trained on the driver's own
 * recordings): every 80 ms the last 110 ms of microphone audio becomes 8 mel frames, the last 76
 * frames one 96-value speech embedding, and the last 16 embeddings (1.3 s) go to the classifier.
 *
 * On Android 13+ a hit is only a candidate: the last [BACK_MS] of audio plus a few live seconds are
 * fed (through a pipe, the microphone stays ours, so no start tone) to the phone's on-device speech
 * recognizer, and only "Hey Drive" in its text wakes the assistant. Whatever follows in the same
 * breath ("Hey Drive, show the tires") comes along as [onWake]'s argument. Without that recognizer the
 * classifier decides alone, with a stricter threshold. Audio never leaves the phone.
 */
class WakeWord(private val context: Context, private val onWake: (rest: String) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile var lastScore = 0f; private set
    @Volatile var error: String? = null; private set

    private val mel by lazy { Interpreter(map("wakeword/melspectrogram.tflite"), Interpreter.Options().setNumThreads(1)).apply { resizeInput(0, intArrayOf(1, RAW)); allocateTensors() } }
    private val emb by lazy { Interpreter(map("wakeword/embedding_model.tflite"), Interpreter.Options().setNumThreads(1)) }
    private val cls by lazy { Interpreter(map("wakeword/hey_drive.tflite"), Interpreter.Options().setNumThreads(1)) }

    /** Candidate check through the recognizer (Android 13+ with on-device recognition). */
    private val prefs = context.getSharedPreferences("wake", Context.MODE_PRIVATE)
    /** Both recognizers refused our audio on this phone before (Samsung: error 5 at once): don't try again. */
    private var verifyOk = Build.VERSION.SDK_INT >= 33 && SpeechWake.available(context) && !prefs.getBoolean(NO_CHECK_KEY, false)
    private var verifyFailures = 0
    /** Audio for the candidate being checked (null = none). Filled by the detector thread. */
    @Volatile private var feed: LinkedBlockingQueue<ShortArray>? = null
    private var checker: SpeechRecognizer? = null
    /** The phone's on-device recognizer refused our audio (Samsung: error 5): try the default (Google) recognizer instead. */
    private var useDefaultChecker = false

    val isRunning get() = running

    /** After false wakes: only very sure hits count for a while. */
    @Volatile private var strictUntil = 0L
    private var bestScore = 0f
    private var bestPeak = 0.0
    private var bestSince = 0L
    private var lastQuietLog = 0L
    fun strictFor(ms: Long) { strictUntil = System.currentTimeMillis() + ms; AppLog.event("wake word: stricter for ${ms / 60_000} min after false wakes") }

    @Synchronized fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "wake-word").apply { priority = Thread.NORM_PRIORITY - 1; start() }
    }

    @Synchronized fun stop() {
        running = false
        thread?.let { if (it !== Thread.currentThread()) it.join(400) }
        thread = null
        main.post { endCheck() }
    }

    @SuppressLint("MissingPermission") // checked by the caller (Assistant)
    private fun loop() {
        var rec: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 2 * 4))
            rec = r
            if (r.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("microphone busy")
            r.startRecording()
            error = null
            val raw = Array(1) { FloatArray(RAW) }
            val melOut = Array(1) { Array(1) { Array(8) { FloatArray(32) } } }
            val frames = ArrayDeque<FloatArray>()
            val embIn = Array(1) { Array(76) { Array(32) { FloatArray(1) } } }
            val embOut = Array(1) { Array(1) { Array(1) { FloatArray(96) } } }
            val feats = ArrayDeque<FloatArray>()
            val clsIn = Array(1) { Array(16) { FloatArray(96) } }
            val clsOut = Array(1) { FloatArray(1) }
            val back = ArrayDeque<ShortArray>()   // the last BACK_MS of audio, for the recognizer
            var hits = 0
            // The model's buffers start empty: no decisions for the first 2 s after (re)starting.
            var quietUntil = System.currentTimeMillis() + 2_000
            var wasChecking = false
            val levels = ArrayDeque<Double>()
            while (running) {
                val chunk = ShortArray(CHUNK)
                var got = 0
                while (got < CHUNK && running) {
                    val n = r.read(chunk, got, CHUNK - got)
                    if (n < 0) throw IllegalStateException("microphone read error $n")
                    got += n
                }
                if (!running) break
                back.addLast(chunk); if (back.size > BACK_MS / 80) back.removeFirst()
                // Loudness of this 80 ms (RMS). Android hands a background recorder pure zeros
                // while another app holds the mic, and the model can score silence highly.
                var sq = 0.0; for (v in chunk) sq += v.toDouble() * v
                levels.addLast(kotlin.math.sqrt(sq / CHUNK)); if (levels.size > LEVEL_CHUNKS) levels.removeFirst()
                val f = feed
                if (f != null) { f.offer(chunk); wasChecking = true; continue }   // a candidate is being checked: just pass audio on
                if (wasChecking) {   // start fresh after a rejected candidate
                    wasChecking = false; frames.clear(); feats.clear(); quietUntil = System.currentTimeMillis() + 500
                }
                System.arraycopy(raw[0], CHUNK, raw[0], 0, RAW - CHUNK)
                for (i in 0 until CHUNK) raw[0][RAW - CHUNK + i] = chunk[i].toFloat()
                mel.run(raw, melOut)
                for (m in melOut[0][0]) { frames.addLast(FloatArray(32) { m[it] / 10f + 2f }); if (frames.size > 76) frames.removeFirst() }
                if (frames.size < 76) continue
                frames.forEachIndexed { t, m -> for (k in 0 until 32) embIn[0][t][k][0] = m[k] }
                emb.run(embIn, embOut)
                feats.addLast(embOut[0][0][0].copyOf()); if (feats.size > 16) feats.removeFirst()
                if (feats.size < 16) continue
                feats.forEachIndexed { t, e -> System.arraycopy(e, 0, clsIn[0][t], 0, 96) }
                cls.run(clsIn, clsOut)
                val score = clsOut[0][0]
                lastScore = score
                // Best score every 30 s (when it got anywhere near), to see what a real "Hey Drive" reaches.
                if (score > bestScore) { bestScore = score; bestPeak = levels.maxOrNull() ?: 0.0 }
                if (System.currentTimeMillis() - bestSince >= 30_000) {
                    if (bestScore >= 0.2f) AppLog.event("wake word: best score %.2f in 30 s (level %.0f)".format(bestScore, bestPeak))
                    bestScore = 0f; bestSince = System.currentTimeMillis()
                }
                val verify = verifyOk
                val strict = System.currentTimeMillis() < strictUntil
                val need = if (verify) (if (strict) THRESHOLD else CANDIDATE) else (if (strict) STRICT else THRESHOLD)
                // Someone must actually have spoken in the last ~1.5 s, loud enough to be a command.
                val peak = levels.maxOrNull() ?: 0.0
                val voiced = peak >= MIN_SPEECH_RMS
                if (score >= need && !voiced && System.currentTimeMillis() - lastQuietLog > 30_000) {
                    lastQuietLog = System.currentTimeMillis()
                    AppLog.event("wake word: score %.2f ignored, no speech (peak level %.0f)".format(score, peak))
                }
                hits = if (score >= need && voiced) hits + 1 else 0
                if (hits < PATIENCE || System.currentTimeMillis() < quietUntil) continue
                hits = 0
                if (verify) {
                    val q = LinkedBlockingQueue<ShortArray>()
                    back.forEach { q.offer(it) }
                    feed = q
                    quietUntil = System.currentTimeMillis() + 1_500
                    AppLog.event("wake candidate %.2f (level %.0f): checking".format(score, peak))
                    main.post { check(q, score) }
                } else {
                    AppLog.event("wake word heard (score %.2f, level %.0f)".format(score, peak))
                    running = false
                    r.stop(); r.release(); rec = null
                    main.post { onWake("") }
                }
            }
        } catch (e: Throwable) {
            error = e.message ?: e.javaClass.simpleName
            AppLog.event("wake word stopped: $error")
            running = false
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            feed?.offer(END)
        }
    }

    // ---- candidate check (main thread) ----

    private var checkDone = true
    private var writer: Thread? = null

    private fun check(q: LinkedBlockingQueue<ShortArray>, score: Float) {
        if (!running) { feed = null; return }
        val pipe = try { ParcelFileDescriptor.createPipe() } catch (e: Exception) { giveUp("pipe: ${e.message}"); return }
        checkDone = false
        // Writer: buffered audio first, then live audio for up to CHECK_MS, then end of stream.
        writer = Thread({
            val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            val buf = ByteBuffer.allocate(CHUNK * 2).order(ByteOrder.LITTLE_ENDIAN)
            val endAt = System.currentTimeMillis() + CHECK_MS
            try {
                while (System.currentTimeMillis() < endAt) {
                    val c = q.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    if (c === END) break
                    buf.clear(); buf.asShortBuffer().put(c); out.write(buf.array(), 0, CHUNK * 2)
                }
            } catch (_: Exception) {
            } finally { try { out.close() } catch (_: Exception) {} }
        }, "wake-check-audio").apply { start() }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
        val sr = try {
            checker ?: (if (useDefaultChecker) SpeechRecognizer.createSpeechRecognizer(context) else SpeechRecognizer.createOnDeviceSpeechRecognizer(context)).also { checker = it }
        } catch (e: Exception) { pipe[0].close(); giveUp("recognizer: ${e.message}"); return }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) {
                if (checkDone) return
                val texts = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val rest = texts.firstNotNullOfOrNull { SpeechWake.match(it) }
                verifyFailures = 0
                AppLog.event("wake candidate %.2f: \"%s\" -> %s".format(score, texts.firstOrNull().orEmpty().take(40), if (rest != null) "yes" else "no"))
                finish(rest)
            }
            override fun onError(error: Int) {
                if (checkDone) return
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) verifyFailures = 0
                else if (++verifyFailures >= 3) {
                    if (!useDefaultChecker) {
                        // Try the other recognizer before letting the model decide alone.
                        AppLog.event("wake check: on-device recognizer error $error, trying the default recognizer")
                        useDefaultChecker = true; verifyFailures = 0
                        endCheck(); checker?.destroy(); checker = null
                        return
                    }
                    giveUp("recognizer error $error"); return
                }
                AppLog.event("wake candidate %.2f: recognizer %d".format(score, error))
                finish(null, rejected = false)
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        // The check runs on our own buffered audio, so the driver should never hear it start.
        BeepMute.mute(context, 1_500)
        try { sr.startListening(intent) } catch (e: Exception) { giveUp("start: ${e.message}"); return }
        pipe[0].close()   // the recognizer holds its own copy
        main.postDelayed({ if (!checkDone) { AppLog.event("wake candidate: no answer"); finish(null, rejected = false) } }, CHECK_MS + 3_000)
    }

    /** Times of recent candidates the recognizer turned down. */
    private val rejects = ArrayDeque<Long>()

    private fun finish(rest: String?, rejected: Boolean = true) {
        if (checkDone) return
        endCheck()
        if (rest == null && rejected) {
            // Several turned-down candidates in a row (noise, radio, talk): stop checking every few
            // seconds and only consider clear hits for a while.
            val now = System.currentTimeMillis()
            rejects.addLast(now); while (rejects.isNotEmpty() && now - rejects.first() > 120_000) rejects.removeFirst()
            if (rejects.size >= 3 && now >= strictUntil) { rejects.clear(); strictFor(10 * 60_000L) }
        }
        if (rest != null && running) {
            running = false   // the detector thread releases the microphone
            thread?.join(400); thread = null
            onWake(rest)
        }
    }

    private fun endCheck() {
        checkDone = true
        feed?.offer(END); feed = null
        try { checker?.cancel() } catch (_: Exception) {}
        // The default (Google) recognizer is shared with the assistant's own listening: holding a
        // second client on it left the assistant with "error 11" (Dec 2026). Release it each time.
        if (useDefaultChecker) { val c = checker; checker = null; main.post { try { c?.destroy() } catch (_: Exception) {} } }
        writer = null
    }

    /** The recognizer can't take our audio on this phone: the classifier decides alone from now on. */
    private fun giveUp(why: String) {
        AppLog.event("wake check unavailable ($why): model alone, threshold $THRESHOLD (remembered)")
        verifyOk = false
        prefs.edit().putBoolean(NO_CHECK_KEY, true).apply()
        endCheck()
        checker?.destroy(); checker = null
    }

    private fun map(name: String): java.nio.MappedByteBuffer {
        val fd = context.assets.openFd(name)
        return FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }

    companion object {
        /** The "Hey Drive" model ships in the app (a build without it hides the feature). */
        fun available(context: Context) = try { context.assets.open("wakeword/hey_drive.tflite").close(); true } catch (_: Exception) { false }
        const val CHUNK = 1280          // 80 ms at 16 kHz
        const val RAW = CHUNK + 480     // gives 8 mel frames
        const val BACK_MS = 2_400       // audio before the hit given to the recognizer
        const val CHECK_MS = 6_000L     // live audio after the hit (room for "…, show the tires")
        /** Score that makes a candidate for the recognizer to confirm. */
        var CANDIDATE = 0.5f
        /** Score that wakes on its own (no recognizer to confirm). */
        var THRESHOLD = 0.9f
        /** 80 ms chunks looked back over for speech (~1.5 s). */
        const val LEVEL_CHUNKS = 19
        /** RMS (16-bit) a spoken "Hey Drive" exceeds at arm's length (Dec 2026 log: real ones 490-5700, false wakes ~185-210). */
        var MIN_SPEECH_RMS = 350.0
        /** Bump the suffix to try the recognizer check again after a change to it. */
        private const val NO_CHECK_KEY = "no_check_v1"
        var PATIENCE = 2
        /** Model alone, after false wakes. */
        var STRICT = 0.97f
        private val END = ShortArray(0)
    }
}
