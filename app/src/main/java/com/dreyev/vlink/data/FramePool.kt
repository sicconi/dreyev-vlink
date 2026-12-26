package com.dreyev.vlink.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

/**
 * Turns RGBA camera frames into upright bitmaps without allocating new ones every frame
 * (ImageProxy.toBitmap plus a rotated copy made ~2.4 MB of garbage per frame, ~50 MB/s with both
 * cameras running, Dec 2026). [slots] upright bitmaps are reused in turn, so one handed out (to the
 * screen, to the lane model) stays untouched for the next slots - 1 frames.
 */
class FramePool(private val slots: Int) {
    private val out = arrayOfNulls<Bitmap>(slots)
    private var next = 0
    private var raw: Bitmap? = null
    private var tight: ByteBuffer? = null
    private val m = Matrix()

    fun upright(img: ImageProxy): Bitmap {
        val w = img.width; val h = img.height
        val deg = ((img.imageInfo.rotationDegrees % 360) + 360) % 360
        val ow = if (deg == 90 || deg == 270) h else w
        val oh = if (deg == 90 || deg == 270) w else h
        val slot = next; next = (next + 1) % slots
        val dst = out[slot]?.takeIf { it.width == ow && it.height == oh && !it.isRecycled }
            ?: Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888).also { out[slot] = it }
        val src = if (deg == 0) dst else raw?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { raw = it }
        copy(img, src, w, h)
        if (deg != 0) {
            m.reset()
            m.postTranslate(-w / 2f, -h / 2f)
            m.postRotate(deg.toFloat())
            m.postTranslate(ow / 2f, oh / 2f)
            Canvas(dst).drawBitmap(src, m, null)
        }
        return dst
    }

    /** RGBA_8888 plane into [b] (same byte order as ARGB_8888 in memory), row padding removed. */
    private fun copy(img: ImageProxy, b: Bitmap, w: Int, h: Int) {
        val p = img.planes[0]
        val buf = p.buffer
        buf.rewind()
        val row = w * 4
        if (p.rowStride == row) { b.copyPixelsFromBuffer(buf); return }
        val t = tight?.takeIf { it.capacity() == row * h } ?: ByteBuffer.allocateDirect(row * h).also { tight = it }
        t.clear()
        for (y in 0 until h) {
            buf.limit(y * p.rowStride + row)
            buf.position(y * p.rowStride)
            t.put(buf)
        }
        buf.limit(buf.capacity())
        t.rewind()
        b.copyPixelsFromBuffer(t)
    }
}

/**
 * Timings of the camera pipelines, written to the app log once a minute ([report]): frames per
 * second and milliseconds per step, so changes can be compared on real drives.
 */
object Perf {
    private val sums = LongArray(K.entries.size)
    private val counts = IntArray(K.entries.size)
    enum class K(val label: String) { ROAD_PREP("road prep"), ROAD_MODEL("road model"), LANES("lanes"), FACE_PREP("face prep"), FACE_MODEL("face model") }

    @Synchronized fun add(k: K, ms: Long) { sums[k.ordinal] += ms; counts[k.ordinal]++ }

    /** Where the road model runs now ("CPU", "GPU"), shown after its timing. */
    @Volatile var roadOn: String? = null

    private var lastWall = 0L
    private var lastCpu = -1L

    /** One log line for the last [periodMs], or null when no camera ran. */
    @Synchronized fun report(context: android.content.Context, periodMs: Long): String? {
        val now = android.os.SystemClock.elapsedRealtime()
        val cpu = android.os.Process.getElapsedCpuTime()
        val cpuPct = if (lastCpu >= 0 && now > lastWall) 100.0 * (cpu - lastCpu) / ((now - lastWall) * Runtime.getRuntime().availableProcessors()) else null
        lastCpu = cpu; lastWall = now
        if (counts.all { it == 0 }) return null
        val s = periodMs / 1000.0
        val parts = K.entries.filter { counts[it.ordinal] > 0 }.map {
            val n = counts[it.ordinal]
            "%s %.1f/s %.0f ms".format(java.util.Locale.US, it.label, n / s, sums[it.ordinal].toDouble() / n) +
                (if (it == K.ROAD_MODEL) roadOn?.let { r -> " ($r)" } ?: "" else "")
        }
        sums.fill(0); counts.fill(0)
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val head = if (android.os.Build.VERSION.SDK_INT >= 30) pm.getThermalHeadroom(10).takeIf { !it.isNaN() }?.times(100f) else null
        val batt = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.div(10f)
        return "perf: " + parts.joinToString(" · ") +
            (cpuPct?.let { " · app CPU %.0f%%".format(java.util.Locale.US, it) } ?: "") +
            (head?.let { " · heat %.0f%% of limit".format(java.util.Locale.US, it) } ?: "") +
            (batt?.let { " · battery %.0f°C".format(java.util.Locale.US, it) } ?: "")
    }
}
