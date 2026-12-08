package com.dreyev.vlink.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * On-device "Hey Drive" detector (openWakeWord pipeline): every 80 ms the last 110 ms of microphone
 * audio becomes 8 mel frames, the last 76 frames become one 96-value speech embedding (Google's
 * speech_embedding model), and the last 16 embeddings (1.3 s) go to the small "Hey Drive"
 * classifier. Audio never leaves the phone. [onWake] runs on the main thread after the microphone
 * has been released, so speech recognition can take it.
 */
class WakeWord(private val context: Context, private val onWake: () -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    /** Last detector score (0..1), for the log. */
    @Volatile var lastScore = 0f; private set
    @Volatile var error: String? = null; private set

    private val mel by lazy { Interpreter(map("wakeword/melspectrogram.tflite"), Interpreter.Options().setNumThreads(1)).apply { resizeInput(0, intArrayOf(1, RAW)); allocateTensors() } }
    private val emb by lazy { Interpreter(map("wakeword/embedding_model.tflite"), Interpreter.Options().setNumThreads(1)) }
    private val cls by lazy { Interpreter(map("wakeword/hey_drive.tflite"), Interpreter.Options().setNumThreads(1)) }

    val isRunning get() = running

    @Synchronized fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "wake-word").apply { priority = Thread.NORM_PRIORITY - 1; start() }
    }

    @Synchronized fun stop() {
        running = false
        thread?.let { if (it !== Thread.currentThread()) it.join(400) }
        thread = null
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
            val chunk = ShortArray(CHUNK)
            val raw = Array(1) { FloatArray(RAW) }
            val melOut = Array(1) { Array(1) { Array(8) { FloatArray(32) } } }
            val frames = ArrayDeque<FloatArray>()
            val embIn = Array(1) { Array(76) { Array(32) { FloatArray(1) } } }
            val embOut = Array(1) { Array(1) { Array(1) { FloatArray(96) } } }
            val feats = ArrayDeque<FloatArray>()
            val clsIn = Array(1) { Array(16) { FloatArray(96) } }
            val clsOut = Array(1) { FloatArray(1) }
            var hits = 0
            while (running) {
                var got = 0
                while (got < CHUNK && running) {
                    val n = r.read(chunk, got, CHUNK - got)
                    if (n < 0) throw IllegalStateException("microphone read error $n")
                    got += n
                }
                if (!running) break
                // Keep the last 480 samples (3 hops of overlap) in front of the new 1280.
                System.arraycopy(raw[0], CHUNK, raw[0], 0, RAW - CHUNK)
                for (i in 0 until CHUNK) raw[0][RAW - CHUNK + i] = chunk[i].toFloat()
                mel.run(raw, melOut)
                for (f in melOut[0][0]) { frames.addLast(FloatArray(32) { f[it] / 10f + 2f }); if (frames.size > 76) frames.removeFirst() }
                if (frames.size < 76) continue
                frames.forEachIndexed { t, f -> for (k in 0 until 32) embIn[0][t][k][0] = f[k] }
                emb.run(embIn, embOut)
                feats.addLast(embOut[0][0][0].copyOf()); if (feats.size > 16) feats.removeFirst()
                if (feats.size < 16) continue
                feats.forEachIndexed { t, e -> System.arraycopy(e, 0, clsIn[0][t], 0, 96) }
                cls.run(clsIn, clsOut)
                val score = clsOut[0][0]
                lastScore = score
                hits = if (score >= THRESHOLD) hits + 1 else 0
                if (hits >= PATIENCE) {
                    AppLog.event("wake word heard (score %.2f)".format(score))
                    running = false
                    r.stop(); r.release(); rec = null
                    main.post(onWake)
                }
            }
        } catch (e: Throwable) {
            error = e.message ?: e.javaClass.simpleName
            AppLog.event("wake word stopped: $error")
            running = false
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
        }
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
        var THRESHOLD = 0.5f
        var PATIENCE = 2
    }
}
