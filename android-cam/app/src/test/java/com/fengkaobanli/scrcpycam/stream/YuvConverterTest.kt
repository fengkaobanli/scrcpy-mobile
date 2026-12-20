package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

class YuvConverterTest {

    @Test
    fun argbToNv21_producesExpectedLumaChromaAndSize() {
        val w = 4
        val h = 4
        // Solid red ARGB
        val red = IntArray(w * h) { 0xFFFF0000.toInt() }
        val nv21 = YuvConverter.argbToNv21(red, w, h)
        assertEquals(w * h * 3 / 2, nv21.size)

        // BT.601 studio range for pure red (255,0,0): Y≈82, U≈90, V≈240
        val y = nv21[0].toInt() and 0xFF
        val v = nv21[w * h].toInt() and 0xFF
        val u = nv21[w * h + 1].toInt() and 0xFF
        assertTrue("Expected Y~82, got $y", abs(y - 82) <= 2)
        assertTrue("Expected V~240, got $v", abs(v - 240) <= 2)
        assertTrue("Expected U~90, got $u", abs(u - 90) <= 2)

        // Solid white (255,255,255): Y≈235, U=128, V=128
        val white = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        val whiteNv21 = YuvConverter.argbToNv21(white, w, h)
        assertTrue(abs((whiteNv21[0].toInt() and 0xFF) - 235) <= 2)
        assertTrue(abs((whiteNv21[w * h].toInt() and 0xFF) - 128) <= 2)
        assertTrue(abs((whiteNv21[w * h + 1].toInt() and 0xFF) - 128) <= 2)
    }

    @Test
    fun argbToYuv420PlanarAndBack_roundTripsColorsAccurately() {
        val w = 8
        val h = 8
        val colors = intArrayOf(
            0xFFFF0000.toInt(), // Red
            0xFF00FF00.toInt(), // Green
            0xFF0000FF.toInt(), // Blue
            0xFFFFFFFF.toInt(), // White
            0xFF000000.toInt(), // Black
            0xFFFFFF00.toInt(), // Yellow
        )
        for (color in colors) {
            val src = IntArray(w * h) { color }
            val yuv = YuvConverter.argbToYuv420Planar(src, w, h)
            val restored = YuvConverter.yuv420PlanarToArgb(yuv)
            val sr = (color ushr 16) and 0xFF
            val sg = (color ushr 8) and 0xFF
            val sb = color and 0xFF
            val dr = (restored[0] ushr 16) and 0xFF
            val dg = (restored[0] ushr 8) and 0xFF
            val db = restored[0] and 0xFF
            assertTrue("R mismatch for 0x${Integer.toHexString(color)}: $sr vs $dr", abs(sr - dr) <= 6)
            assertTrue("G mismatch for 0x${Integer.toHexString(color)}: $sg vs $dg", abs(sg - dg) <= 6)
            assertTrue("B mismatch for 0x${Integer.toHexString(color)}: $sb vs $db", abs(sb - db) <= 6)
        }
    }

    @Test
    fun writeAndExtractYuv420Planes_handlesRowPaddingAndSemiPlanarInterleaving() {
        val w = 6
        val h = 4
        val srcArgb = IntArray(w * h) { idx ->
            val r = (idx * 17) and 0xFF
            val g = (idx * 31) and 0xFF
            val b = (idx * 53) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val expected = YuvConverter.argbToYuv420Planar(srcArgb, w, h)

        // Simulate hardware ImageWriter with padded rowStride and semi-planar NV12 UV (pixelStride = 2)
        val yRowStride = 16
        val uvRowStride = 16
        val yBuf = ByteBuffer.allocate(yRowStride * h)
        val uvShared = ByteArray(uvRowStride * (h / 2) + 2)
        val uBuf = ByteBuffer.wrap(uvShared, 0, uvShared.size).slice()
        val vBuf = ByteBuffer.wrap(uvShared, 1, uvShared.size - 1).slice()

        YuvConverter.writeYuv420ToPlanes(
            yuv = expected,
            yOut = yBuf,
            yRowStride = yRowStride,
            yPixelStride = 1,
            uOut = uBuf,
            uRowStride = uvRowStride,
            uPixelStride = 2,
            vOut = vBuf,
            vRowStride = uvRowStride,
            vPixelStride = 2,
        )

        val extracted = YuvConverter.extractYuv420FromPlanes(
            width = w,
            height = h,
            yIn = yBuf,
            yRowStride = yRowStride,
            yPixelStride = 1,
            uIn = uBuf,
            uRowStride = uvRowStride,
            uPixelStride = 2,
            vIn = vBuf,
            vRowStride = uvRowStride,
            vPixelStride = 2,
        )

        assertArrayEquals(expected.y, extracted.y)
        assertArrayEquals(expected.u, extracted.u)
        assertArrayEquals(expected.v, extracted.v)
    }

    @Test
    fun transformArgb_rotations0_90_180_270_andMirrorAreExact() {
        // 3x2 grid:
        // [1, 2, 3]
        // [4, 5, 6]
        val src = intArrayOf(1, 2, 3, 4, 5, 6)

        // 0°
        val r0 = YuvConverter.transformArgb(src, 3, 2, 0, false)
        assertEquals(3, r0.width)
        assertEquals(2, r0.height)
        assertArrayEquals(intArrayOf(1, 2, 3, 4, 5, 6), r0.pixels)

        // 90° clockwise -> 2x3:
        // [4, 1]
        // [5, 2]
        // [6, 3]
        val r90 = YuvConverter.transformArgb(src, 3, 2, 90, false)
        assertEquals(2, r90.width)
        assertEquals(3, r90.height)
        assertArrayEquals(intArrayOf(4, 1, 5, 2, 6, 3), r90.pixels)

        // 180° -> 3x2:
        // [6, 5, 4]
        // [3, 2, 1]
        val r180 = YuvConverter.transformArgb(src, 3, 2, 180, false)
        assertEquals(3, r180.width)
        assertEquals(2, r180.height)
        assertArrayEquals(intArrayOf(6, 5, 4, 3, 2, 1), r180.pixels)

        // 270° clockwise -> 2x3:
        // [3, 6]
        // [2, 5]
        // [1, 4]
        val r270 = YuvConverter.transformArgb(src, 3, 2, 270, false)
        assertEquals(2, r270.width)
        assertEquals(3, r270.height)
        assertArrayEquals(intArrayOf(3, 6, 2, 5, 1, 4), r270.pixels)

        // 0° + horizontal mirror -> 3x2:
        // [3, 2, 1]
        // [6, 5, 4]
        val mirrored = YuvConverter.transformArgb(src, 3, 2, 0, true)
        assertArrayEquals(intArrayOf(3, 2, 1, 6, 5, 4), mirrored.pixels)
    }

    @Test
    fun transformAndScaleYuv420_rotates90AndPreservesDimensions() {
        // 4x2 luma where top row is dark (30) and bottom row is bright (220)
        val y = byteArrayOf(
            30, 30, 30, 30,
            220.toByte(), 220.toByte(), 220.toByte(), 220.toByte(),
        )
        val u = byteArrayOf(128.toByte(), 128.toByte())
        val v = byteArrayOf(128.toByte(), 128.toByte())
        val src = YuvConverter.Yuv420Frame(4, 2, y, u, v)

        // After 90° clockwise rotation, dimensions become 2x4: left column=220 (bottom row), right column=30 (top row)
        val rotated = YuvConverter.transformAndScaleYuv420(src, 90, false, 2, 4)
        assertEquals(2, rotated.width)
        assertEquals(4, rotated.height)
        for (row in 0 until 4) {
            assertEquals(220, rotated.y[row * 2].toInt() and 0xFF)
            assertEquals(30, rotated.y[row * 2 + 1].toInt() and 0xFF)
        }
    }

    @Test
    fun scaleArgbCenterCrop_preservesCenterWithoutDistortion() {
        // 8x4 frame with white 4x4 center square and black left/right bars
        val src = IntArray(8 * 4) { idx ->
            val x = idx % 8
            if (x in 2..5) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        // Center crop into 4x4 square should yield all white pixels
        val scaled = YuvConverter.scaleArgbCenterCrop(src, 8, 4, 4, 4)
        assertEquals(16, scaled.size)
        for (px in scaled) {
            assertEquals(0xFFFFFFFF.toInt(), px)
        }
    }

    @Test
    fun nv12ToYuv420Planar_unpacksTightlyPackedCbCrExact() {
        val w = 4
        val h = 4
        val yExpected = ByteArray(w * h) { (16 + it * 10).toByte() }
        val uExpected = byteArrayOf(80, 100, 120, 140.toByte())
        val vExpected = byteArrayOf(200.toByte(), 180.toByte(), 160.toByte(), 90)
        val nv12 = ByteArray(w * h * 3 / 2)
        System.arraycopy(yExpected, 0, nv12, 0, yExpected.size)
        for (i in 0 until 4) {
            nv12[w * h + i * 2] = uExpected[i]
            nv12[w * h + i * 2 + 1] = vExpected[i]
        }

        val planar = YuvConverter.nv12ToYuv420Planar(nv12, w, h)
        assertEquals(w, planar.width)
        assertEquals(h, planar.height)
        assertArrayEquals(yExpected, planar.y)
        assertArrayEquals(uExpected, planar.u)
        assertArrayEquals(vExpected, planar.v)
    }
}
