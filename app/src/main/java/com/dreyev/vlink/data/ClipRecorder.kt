package com.dreyev.vlink.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Event clips from the rear camera. While a drive is being logged, the camera records nonstop
 * into short segments in the app's private cache, keeping only the last [KEEP_MS]. When a
 * maneuver is detected, the segments covering [BEFORE_MS] before its start to [AFTER_MS] after
 * its end are joined (no re-encoding) into one clip in Downloads/dreyev-vlink/clips.
 * Video only: no microphone.
 */
class ClipRecorder(private val context: Context, private val scope: CoroutineScope) {
    private class Segment(val file: File, val startMs: Long, val endMs: Long)
    private class Pending(val id: Long, val fromMs: Long, val toMs: Long, val name: String)

    private val dir = File(context.cacheDir, "clipbuf")
    private val outDir = File(context.cacheDir, "clips")
    private val lock = Any()
    private val segments = ArrayList<Segment>()            // finished, oldest first (guarded by lock)
    private val pending = ArrayList<Pending>()             // main thread only
    private val main = Handler(Looper.getMainLooper())
    private val exec = ContextCompat.getMainExecutor(context)
    private var provider: ProcessCameraProvider? = null
    private var capture: VideoCapture<Recorder>? = null
    private var current: Recording? = null
    private var running = false

    private val _clips = MutableStateFlow<Map<Long, Uri>>(emptyMap())
    /** Saved clip for each event, by the event's id (its start time). */
    val clips: StateFlow<Map<Long, Uri>> = _clips
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    /** Start the rolling recording. Call on the main thread with a started lifecycle (the service). */
    fun start(owner: LifecycleOwner, rotation: Int) {
        if (running) return
        running = true
        dir.deleteRecursively(); dir.mkdirs()
        synchronized(lock) { segments.clear() }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!running) return@addListener
            try {
                val p = future.get()
                val recorder = Recorder.Builder()
                    // 720p keeps clips small (about 6–8 MB) and the phone cooler on the dash.
                    .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.higherQualityOrLowerThan(Quality.HD)))
                    .build()
                val vc = VideoCapture.withOutput(recorder).also { it.targetRotation = rotation }
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                provider = p; capture = vc
                AppLog.event("clips: camera recording started")
                nextSegment()
            } catch (e: Exception) {
                AppLog.error("clips: camera could not start", e)
                running = false
            }
        }, exec)
    }

    fun stop() {
        if (!running) return
        running = false
        current?.stop(); current = null
        main.removeCallbacksAndMessages(null)
        try { provider?.unbindAll() } catch (_: Exception) {}
        provider = null; capture = null
        _recording.value = false
        AppLog.event("clips: camera recording stopped")
    }

    /** An event was detected: save a clip around it once the "after" part has been recorded. */
    fun request(id: Long, startMs: Long, endMs: Long, label: String) {
        main.post {
            if (!running) return@post
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startMs))
            val p = Pending(id, startMs - BEFORE_MS, endMs + AFTER_MS, "clip-$stamp-$label.mp4")
            pending += p
            // Close the running segment right after the window, so the clip needn't wait for it.
            main.postDelayed({ if (pending.contains(p)) current?.stop() }, (p.toMs - System.currentTimeMillis()).coerceAtLeast(0) + 200)
        }
    }

    @SuppressLint("MissingPermission")
    private fun nextSegment() {
        val vc = capture ?: return
        if (!running) return
        val file = File(dir, "seg-${System.currentTimeMillis()}.mp4")
        var started = 0L
        val rec = vc.output.prepareRecording(context, FileOutputOptions.Builder(file).build()).start(exec) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> { started = System.currentTimeMillis(); _recording.value = true }
                is VideoRecordEvent.Finalize -> {
                    if (ev.hasError()) AppLog.event("clips: segment ended with error ${ev.error}: ${ev.cause?.message}")
                    if (started > 0 && file.length() > 0) synchronized(lock) { segments += Segment(file, started, System.currentTimeMillis()) }
                    else file.delete()
                    trim()
                    if (running) nextSegment() else _recording.value = false
                    serve()
                }
            }
        }
        current = rec
        main.postDelayed({ if (current === rec) rec.stop() }, SEGMENT_MS)
    }

    private fun trim() {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        synchronized(lock) {
            while (segments.isNotEmpty() && segments.first().endMs < cutoff) segments.removeAt(0).file.delete()
        }
    }

    /** Build every clip whose window is now fully on disk. */
    private fun serve() {
        val lastEnd = synchronized(lock) { segments.lastOrNull()?.endMs } ?: return
        val ready = pending.filter { it.toMs <= lastEnd }
        pending -= ready.toSet()
        for (p in ready) scope.launch(Dispatchers.IO) { build(p) }
    }

    private fun build(p: Pending) {
        outDir.mkdirs()
        val out = File(outDir, p.name)
        try {
            synchronized(lock) {
                val parts = segments.filter { it.endMs > p.fromMs && it.startMs < p.toMs }
                if (parts.isEmpty()) { AppLog.event("clips: nothing recorded for ${p.name}"); return }
                join(parts, p.fromMs, p.toMs, out)
            }
            val uri = Downloads.saveUri(context, out, "video/mp4", "clips")
            out.delete()
            if (uri != null) {
                _clips.value = _clips.value + (p.id to uri)
                AppLog.event("clips: saved ${Downloads.displayPath("clips/" + p.name)}")
            } else AppLog.event("clips: could not save ${p.name} to Downloads")
        } catch (e: Exception) {
            AppLog.error("clips: could not build ${p.name}", e)
            out.delete()
        }
    }

    /** Copy the video samples of [parts] between the two wall-clock times into one MP4. */
    private fun join(parts: List<Segment>, fromMs: Long, toMs: Long, out: File) {
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            MediaMetadataRetriever().apply {
                try {
                    setDataSource(parts.first().file.path)
                    extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { muxer.setOrientationHint(it) }
                } finally { release() }
            }
            var track = -1
            var clipZeroUs = Long.MIN_VALUE
            var lastPts = -1L
            val info = MediaCodec.BufferInfo()
            for ((i, seg) in parts.withIndex()) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(seg.file.path)
                    val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: continue
                    ex.selectTrack(t)
                    val format = ex.getTrackFormat(t)
                    if (track < 0) { track = muxer.addTrack(format); muxer.start() }
                    val buf = ByteBuffer.allocate(if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 4 shl 20)
                    // The first part starts at the key frame just before the window opens.
                    if (i == 0) ex.seekTo(((fromMs - seg.startMs) * 1000).coerceAtLeast(0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val endUs = (toMs - seg.startMs) * 1000
                    while (true) {
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) break
                        val ts = ex.sampleTime
                        if (ts > endUs) break
                        val wallUs = seg.startMs * 1000 + ts
                        if (clipZeroUs == Long.MIN_VALUE) clipZeroUs = wallUs
                        var pts = wallUs - clipZeroUs
                        if (pts <= lastPts) pts = lastPts + 1_000
                        lastPts = pts
                        info.set(0, n, pts, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(track, buf, info)
                        ex.advance()
                    }
                } finally { ex.release() }
            }
            if (track < 0) error("no video track")
            muxer.stop()
        } finally { muxer.release() }
    }

    companion object {
        const val SEGMENT_MS = 10_000L
        /** Long enough for a drift event, which is reported about 15 s after it ends. */
        const val KEEP_MS = 50_000L
        const val BEFORE_MS = 6_000L
        const val AFTER_MS = 6_000L
    }
}
