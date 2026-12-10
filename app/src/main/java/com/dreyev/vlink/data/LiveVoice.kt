package com.dreyev.vlink.data

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.dreyev.vlink.obd.GeminiLive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** OkHttp WebSocket for [GeminiLive], with the headers that let an Android-restricted key work. */
class LiveSocketFactory(private val packageName: String, private val certSha1: () -> String?) {
    private val client by lazy { OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build() }

    fun connect(url: String, l: GeminiLive.Listener): GeminiLive.Socket {
        val req = Request.Builder().url(url).header("X-Android-Package", packageName)
            .apply { certSha1()?.let { header("X-Android-Cert", it) } }.build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = l.onMessage(text)
            // The Live API sends its JSON in binary frames too.
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = l.onMessage(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); l.onClosed(code, reason) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = l.onClosed(code, reason)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                l.onFailure(Exception((response?.let { "HTTP ${it.code} " } ?: "") + (t.message ?: t.javaClass.simpleName)))
        })
        return object : GeminiLive.Socket {
            override fun send(text: String) = ws.send(text)
            override fun close() { ws.close(1000, null) }
        }
    }
}

/**
 * Plays Gemini Live's spoken answer (24 kHz mono 16-bit PCM) as it streams in. Each answer is a
 * [begin] .. [finish] pair; [stop] cuts it off (mic tapped, conversation closed).
 */
class LivePlayer {
    private val exec = Executors.newSingleThreadExecutor()
    private var track: AudioTrack? = null          // exec thread
    private var frames = 0L                        // exec thread: frames written this answer
    @Volatile private var gen = 0

    fun begin() { val g = ++gen; exec.execute { if (g == gen) { track?.let { it.pause(); it.flush() }; frames = 0 } } }

    fun write(pcm: ByteArray) {
        val g = gen
        exec.execute {
            if (g != gen) return@execute
            val t = track ?: create().also { track = it }
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
            t.write(pcm, 0, pcm.size)
            frames += pcm.size / 2
        }
    }

    /** After the last chunk: [onDone] once it has all been heard (or was stopped). */
    fun finish(onDone: () -> Unit) {
        val g = gen
        exec.execute {
            val t = track
            if (t != null && g == gen && frames > 0) {
                val end = System.currentTimeMillis() + frames * 1000 / GeminiLive.SAMPLE_RATE + 2_000
                while (g == gen && (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < frames && System.currentTimeMillis() < end) Thread.sleep(40)
                if (g == gen) { t.pause(); t.flush() }
            }
            if (g == gen) onDone()
        }
    }

    /** Silence now (the pending [finish] is dropped). */
    fun stop() {
        gen++
        try { track?.let { it.pause(); it.flush() } } catch (_: Exception) {}
    }

    private fun create(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(GeminiLive.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(GeminiLive.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 4, GeminiLive.SAMPLE_RATE))   // ~0.5 s+
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}
