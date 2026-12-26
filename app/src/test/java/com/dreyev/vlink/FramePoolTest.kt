package com.dreyev.vlink

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import app.cash.paparazzi.Paparazzi
import com.dreyev.vlink.data.FramePool
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.nio.ByteBuffer

/** FramePool must give exactly what toBitmap() + a rotated copy gave (runs inside Paparazzi's Android). */
class FramePoolTest {
    @get:Rule val paparazzi = Paparazzi()

    private fun proxy(w: Int, h: Int, stride: Int, deg: Int, px: (Int, Int) -> Int): ImageProxy {
        val buf = ByteBuffer.allocateDirect(stride * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = px(x, y); val o = y * stride + x * 4
            buf.put(o, ((c shr 16) and 0xFF).toByte()); buf.put(o + 1, ((c shr 8) and 0xFF).toByte())
            buf.put(o + 2, (c and 0xFF).toByte()); buf.put(o + 3, 0xFF.toByte())
        }
        val plane = object : ImageProxy.PlaneProxy {
            override fun getRowStride() = stride
            override fun getPixelStride() = 4
            override fun getBuffer(): ByteBuffer = buf
        }
        val info = object : ImageInfo {
            override fun getTagBundle() = androidx.camera.core.impl.TagBundle.emptyBundle()
            override fun getTimestamp() = 0L
            override fun getRotationDegrees() = deg
            override fun getSensorToBufferTransformMatrix() = Matrix()
            override fun populateExifData(exifBuilder: androidx.camera.core.impl.utils.ExifData.Builder) {}
        }
        return object : ImageProxy {
            override fun close() {}
            override fun getCropRect() = android.graphics.Rect(0, 0, w, h)
            override fun setCropRect(rect: android.graphics.Rect?) {}
            override fun getFormat() = android.graphics.PixelFormat.RGBA_8888
            override fun getHeight() = h
            override fun getWidth() = w
            override fun getPlanes() = arrayOf<ImageProxy.PlaneProxy>(plane)
            override fun getImageInfo() = info
            override fun getImage(): android.media.Image? = null
        }
    }

    private fun color(x: Int, y: Int) = (0xFF shl 24) or ((x * 40) shl 16) or ((y * 60) shl 8) or (x + y)

    private fun check(deg: Int, stride: Int) {
        val w = 5; val h = 3
        // Reference = what CameraX's toBitmap() does for RGBA frames: copyPixelsFromBuffer of the bytes.
        val ref = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val compact = proxy(w, h, w * 4, 0, ::color).planes[0].buffer
        compact.rewind(); ref.copyPixelsFromBuffer(compact)
        val want = if (deg == 0) ref else Bitmap.createBitmap(ref, 0, 0, w, h, Matrix().apply { postRotate(deg.toFloat()) }, true)
        val pool = FramePool(2)
        repeat(3) {
            val got = pool.upright(proxy(w, h, stride, deg, ::color))
            assertEquals(want.width, got.width); assertEquals(want.height, got.height)
            for (y in 0 until want.height) for (x in 0 until want.width)
                assertEquals("deg $deg at $x,$y", Integer.toHexString(want.getPixel(x, y)), Integer.toHexString(got.getPixel(x, y)))
        }
    }

    @Test fun upright0() = check(0, 20)
    @Test fun upright90() = check(90, 20)
    @Test fun upright180() = check(180, 20)
    @Test fun upright270() = check(270, 20)
    @Test fun paddedRows() = check(90, 32)
}
