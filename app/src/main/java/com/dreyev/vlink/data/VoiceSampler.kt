package com.dreyev.vlink.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the person's own "Hey Drive" takes and some normal talk (16 kHz mono WAV, the format the
 * wake-word training uses) into Downloads/dreyev-vlink/hey-drive-samples, to train a model on their voice.
 */
class VoiceSampler(private val context: Context) {
    val session: String = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    /** Records [seconds] of audio to Downloads; [level] gets 0..1 loudness while recording. Returns the path shown to the person. */
    @SuppressLint("MissingPermission") // the screen asks for the microphone first
    suspend fun record(name: String, seconds: Double, level: (Float) -> Unit): String? = withContext(Dispatchers.IO) {
        val n = (16_000 * seconds).toInt()
        val pcm = ShortArray(n)
        val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) return@withContext null
            rec.startRecording()
            var got = 0
            while (got < n && isActive) {
                val r = rec.read(pcm, got, minOf(1600, n - got))
                if (r < 0) break
                var peak = 0
                for (i in got until got + r) peak = maxOf(peak, kotlin.math.abs(pcm[i].toInt()))
                level(peak / 32768f)
                got += r
            }
            rec.stop()
            if (!isActive) return@withContext null
        } finally { rec.release() }
        val f = File(context.cacheDir, "$name-$session.wav")
        writeWav(f, pcm)
        Downloads.saveUri(context, f, "audio/wav", SUB)?.let { f.delete(); "Downloads/${Downloads.FOLDER}/$SUB/${f.name}" }
    }

    private fun writeWav(f: File, pcm: ShortArray) {
        RandomAccessFile(f, "rw").use { o ->
            o.setLength(0)
            val data = pcm.size * 2
            fun i32(v: Int) { o.write(v and 0xFF); o.write((v shr 8) and 0xFF); o.write((v shr 16) and 0xFF); o.write((v shr 24) and 0xFF) }
            fun i16(v: Int) { o.write(v and 0xFF); o.write((v shr 8) and 0xFF) }
            o.writeBytes("RIFF"); i32(36 + data); o.writeBytes("WAVE"); o.writeBytes("fmt "); i32(16); i16(1); i16(1); i32(16_000); i32(32_000); i16(2); i16(16)
            o.writeBytes("data"); i32(data)
            val b = ByteArray(data); for (i in pcm.indices) { b[2 * i] = pcm[i].toByte(); b[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() }
            o.write(b)
        }
    }

    companion object {
        const val SUB = "hey-drive-samples"
        const val TAKES = 20
        /** How to say each take, so the samples cover the ways it will really be said. */
        val HINTS = listOf("normally", "normally", "a bit louder", "softly", "quickly", "slowly", "as a question", "tired", "impatient",
            "with the radio on", "looking at the road, not the phone", "from the driver's seat", "normally", "louder", "quietly",
            "with a pause: Hey… Drive", "cheerfully", "with the window open or fan on", "normally", "your choice")
    }
}
