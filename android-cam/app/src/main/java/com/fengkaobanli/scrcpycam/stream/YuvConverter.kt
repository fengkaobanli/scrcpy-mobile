package com.fengkaobanli.scrcpycam.stream

import java.nio.ByteBuffer

/**
 * Pure-JVM pixel format conversion, rotation, mirroring, center-crop scaling, and
 * stride-aware YUV_420_888 plane packing/unpacking.
 *
 * Designed to avoid Android framework dependencies so every math path is unit-tested on JVM
 * and safely usable inside both the receiver app and hooked target app processes.
 */
object YuvConverter {

    data class ArgbFrame(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
    )

    /**
     * Planar YUV 4:2:0 (I420 layout):
     * - y: width * height
     * - u: ((width + 1) / 2) * ((height + 1) / 2)
     * - v: ((width + 1) / 2) * ((height + 1) / 2)
     */
    data class Yuv420Frame(
        val width: Int,
        val height: Int,
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
    ) {
        val chromaWidth: Int get() = (width + 1) / 2
        val chromaHeight: Int get() = (height + 1) / 2

        fun toPackedI420(): ByteArray {
            val out = ByteArray(y.size + u.size + v.size)
            System.arraycopy(y, 0, out, 0, y.size)
            System.arraycopy(u, 0, out, y.size, u.size)
            System.arraycopy(v, 0, out, y.size + u.size, v.size)
            return out
        }

        companion object {
            fun fromPackedI420(data: ByteArray, width: Int, height: Int): Yuv420Frame {
                val ySize = width * height
                val cSize = ((width + 1) / 2) * ((height + 1) / 2)
                require(data.size >= ySize + cSize * 2) {
                    "Packed I420 buffer too small: ${data.size} < ${ySize + cSize * 2}"
                }
                val y = data.copyOfRange(0, ySize)
                val u = data.copyOfRange(ySize, ySize + cSize)
                val v = data.copyOfRange(ySize + cSize, ySize + cSize * 2)
                return Yuv420Frame(width, height, y, u, v)
            }
        }
    }

    /**
     * Normalizes degrees to one of {0, 90, 180, 270}.
     */
    fun normalizeRotationDegrees(degrees: Int): Int {
        val mod = ((degrees % 360) + 360) % 360
        return when {
            mod < 45 || mod >= 315 -> 0
            mod < 135 -> 90
            mod < 225 -> 180
            else -> 270
        }
    }

    /**
     * Applies clockwise rotation (0/90/180/270) followed by optional horizontal mirror.
     */
    fun transformArgb(
        src: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
    ): ArgbFrame {
        require(srcWidth > 0 && srcHeight > 0) { "Invalid dimensions: ${srcWidth}x${srcHeight}" }
        require(src.size >= srcWidth * srcHeight) { "Source ARGB array too small" }

        val rot = normalizeRotationDegrees(rotationDegrees)
        if (rot == 0 && !mirrorHorizontal) {
            return ArgbFrame(src.copyOf(srcWidth * srcHeight), srcWidth, srcHeight)
        }

        val dstWidth = if (rot == 90 || rot == 270) srcHeight else srcWidth
        val dstHeight = if (rot == 90 || rot == 270) srcWidth else srcHeight
        val dst = IntArray(dstWidth * dstHeight)

        for (sy in 0 until srcHeight) {
            val rowOffset = sy * srcWidth
            for (sx in 0 until srcWidth) {
                var dx: Int
                var dy: Int
                when (rot) {
                    0 -> {
                        dx = sx
                        dy = sy
                    }
                    90 -> {
                        dx = srcHeight - 1 - sy
                        dy = sx
                    }
                    180 -> {
                        dx = srcWidth - 1 - sx
                        dy = srcHeight - 1 - sy
                    }
                    else -> { // 270
                        dx = sy
                        dy = srcWidth - 1 - sx
                    }
                }
                if (mirrorHorizontal) {
                    dx = dstWidth - 1 - dx
                }
                dst[dy * dstWidth + dx] = src[rowOffset + sx]
            }
        }
        return ArgbFrame(dst, dstWidth, dstHeight)
    }

    /**
     * Scales an ARGB frame to [dstWidth] x [dstHeight] using aspect-preserving center crop
     * so QR codes never suffer aspect-ratio distortion.
     */
    fun scaleArgbCenterCrop(
        src: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
    ): IntArray {
        require(srcWidth > 0 && srcHeight > 0 && dstWidth > 0 && dstHeight > 0)
        if (srcWidth == dstWidth && srcHeight == dstHeight) {
            return src.copyOf(srcWidth * srcHeight)
        }

        val srcAspect = srcWidth.toDouble() / srcHeight.toDouble()
        val dstAspect = dstWidth.toDouble() / dstHeight.toDouble()

        val cropW: Double
        val cropH: Double
        val cropX: Double
        val cropY: Double

        if (srcAspect > dstAspect) {
            // Source is wider than target: crop left/right
            cropH = srcHeight.toDouble()
            cropW = cropH * dstAspect
            cropX = (srcWidth - cropW) * 0.5
            cropY = 0.0
        } else {
            // Source is taller than target: crop top/bottom
            cropW = srcWidth.toDouble()
            cropH = cropW / dstAspect
            cropX = 0.0
            cropY = (srcHeight - cropH) * 0.5
        }

        val dst = IntArray(dstWidth * dstHeight)
        val xMap = IntArray(dstWidth) { dx ->
            val sx = (cropX + (dx + 0.5) * cropW / dstWidth).toInt()
            sx.coerceIn(0, srcWidth - 1)
        }

        for (dy in 0 until dstHeight) {
            val sy = (cropY + (dy + 0.5) * cropH / dstHeight).toInt().coerceIn(0, srcHeight - 1)
            val srcRow = sy * srcWidth
            val dstRow = dy * dstWidth
            for (dx in 0 until dstWidth) {
                dst[dstRow + dx] = src[srcRow + xMap[dx]]
            }
        }
        return dst
    }

    /**
     * Converts ARGB_8888 pixels to NV21 (Y plane followed by interleaved V, U bytes).
     * Uses standard BT.601 full-range integer coefficients matching Android Camera YUV.
     */
    fun argbToNv21(argb: IntArray, width: Int, height: Int): ByteArray {
        val planar = argbToYuv420Planar(argb, width, height)
        return yuv420PlanarToNv21(planar)
    }

    /**
     * Converts ARGB_8888 pixels to planar YUV 4:2:0 (I420).
     */
    fun argbToYuv420Planar(argb: IntArray, width: Int, height: Int): Yuv420Frame {
        require(width > 0 && height > 0)
        require(argb.size >= width * height)

        val yPlane = ByteArray(width * height)
        val chromaW = (width + 1) / 2
        val chromaH = (height + 1) / 2
        val uPlane = ByteArray(chromaW * chromaH)
        val vPlane = ByteArray(chromaW * chromaH)

        var yIndex = 0
        for (j in 0 until height) {
            for (i in 0 until width) {
                val pixel = argb[yIndex]
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF

                val yVal = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yPlane[yIndex++] = clampByte(yVal)

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val uVal = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val vVal = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val cIdx = (j shr 1) * chromaW + (i shr 1)
                    uPlane[cIdx] = clampByte(uVal)
                    vPlane[cIdx] = clampByte(vVal)
                }
            }
        }

        return Yuv420Frame(width, height, yPlane, uPlane, vPlane)
    }

    fun yuv420PlanarToNv21(frame: Yuv420Frame): ByteArray {
        val ySize = frame.width * frame.height
        val cSize = frame.chromaWidth * frame.chromaHeight
        val nv21 = ByteArray(ySize + cSize * 2)
        System.arraycopy(frame.y, 0, nv21, 0, ySize)
        var uvPos = ySize
        for (i in 0 until cSize) {
            nv21[uvPos++] = frame.v[i]
            nv21[uvPos++] = frame.u[i]
        }
        return nv21
    }

    fun nv21ToYuv420Planar(nv21: ByteArray, width: Int, height: Int): Yuv420Frame {
        val ySize = width * height
        val chromaW = (width + 1) / 2
        val chromaH = (height + 1) / 2
        val cSize = chromaW * chromaH
        require(nv21.size >= ySize + cSize * 2)

        val y = nv21.copyOfRange(0, ySize)
        val u = ByteArray(cSize)
        val v = ByteArray(cSize)
        var uvPos = ySize
        for (i in 0 until cSize) {
            v[i] = nv21[uvPos++]
            u[i] = nv21[uvPos++]
        }
        return Yuv420Frame(width, height, y, u, v)
    }

    /**
     * Unpacks tightly-packed RAW NV12 (W*H luma plane followed immediately by W*(H/2) interleaved
     * CbCr plane with zero row padding) into planar I420 [Yuv420Frame].
     */
    fun nv12ToYuv420Planar(nv12: ByteArray, width: Int, height: Int): Yuv420Frame {
        require(width >= 2 && height >= 2 && (width and 1) == 0 && (height and 1) == 0) {
            "RAW NV12 requires positive even dimensions, got ${width}x${height}"
        }
        val ySize = width * height
        val chromaW = width / 2
        val chromaH = height / 2
        val cSize = chromaW * chromaH
        require(nv12.size >= ySize + cSize * 2) {
            "RAW NV12 buffer too small: ${nv12.size} < ${ySize + cSize * 2}"
        }

        val y = nv12.copyOfRange(0, ySize)
        val u = ByteArray(cSize)
        val v = ByteArray(cSize)
        var uvPos = ySize
        for (i in 0 until cSize) {
            u[i] = nv12[uvPos++]
            v[i] = nv12[uvPos++]
        }
        return Yuv420Frame(width, height, y, u, v)
    }

    /**
     * Converts planar YUV 4:2:0 (BT.601 studio range) back to ARGB_8888 pixels.
     */
    fun yuv420PlanarToArgb(frame: Yuv420Frame): IntArray {
        val w = frame.width
        val h = frame.height
        val chromaW = frame.chromaWidth
        val out = IntArray(w * h)

        for (j in 0 until h) {
            val yRow = j * w
            val cRow = (j shr 1) * chromaW
            for (i in 0 until w) {
                val y = (frame.y[yRow + i].toInt() and 0xFF) - 16
                val cIdx = cRow + (i shr 1)
                val u = (frame.u[cIdx].toInt() and 0xFF) - 128
                val v = (frame.v[cIdx].toInt() and 0xFF) - 128

                val y1192 = 1192 * (if (y < 0) 0 else y)
                var r = y1192 + 1634 * v
                var g = y1192 - 833 * v - 400 * u
                var b = y1192 + 2066 * u

                r = r.coerceIn(0, 262143) shr 10
                g = g.coerceIn(0, 262143) shr 10
                b = b.coerceIn(0, 262143) shr 10

                out[yRow + i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Transforms a planar YUV 4:2:0 frame (rotate + mirror + aspect-preserving center-crop scale)
     * directly in YUV space, avoiding redundant RGB round-trips for H.264 frames.
     */
    fun transformAndScaleYuv420(
        src: Yuv420Frame,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        dstWidth: Int,
        dstHeight: Int,
    ): Yuv420Frame {
        val rot = normalizeRotationDegrees(rotationDegrees)
        val rotW = if (rot == 90 || rot == 270) src.height else src.width
        val rotH = if (rot == 90 || rot == 270) src.width else src.height

        if (rot == 0 && !mirrorHorizontal && src.width == dstWidth && src.height == dstHeight) {
            return src
        }

        val srcAspect = rotW.toDouble() / rotH.toDouble()
        val dstAspect = dstWidth.toDouble() / dstHeight.toDouble()

        val cropW: Double
        val cropH: Double
        val cropX: Double
        val cropY: Double
        if (srcAspect > dstAspect) {
            cropH = rotH.toDouble()
            cropW = cropH * dstAspect
            cropX = (rotW - cropW) * 0.5
            cropY = 0.0
        } else {
            cropW = rotW.toDouble()
            cropH = cropW / dstAspect
            cropX = 0.0
            cropY = (rotH - cropH) * 0.5
        }

        val yOut = ByteArray(dstWidth * dstHeight)
        val dstCW = (dstWidth + 1) / 2
        val dstCH = (dstHeight + 1) / 2
        val uOut = ByteArray(dstCW * dstCH)
        val vOut = ByteArray(dstCW * dstCH)
        val srcCW = src.chromaWidth

        val rxMap = IntArray(dstWidth) { dx ->
            val rx = (cropX + (dx + 0.5) * cropW / dstWidth).toInt().coerceIn(0, rotW - 1)
            if (mirrorHorizontal) (rotW - 1 - rx) else rx
        }

        for (dy in 0 until dstHeight) {
            val ry = (cropY + (dy + 0.5) * cropH / dstHeight).toInt().coerceIn(0, rotH - 1)
            val dstRow = dy * dstWidth
            val writeChromaRow = (dy and 1) == 0
            val dstCRow = (dy shr 1) * dstCW

            for (dx in 0 until dstWidth) {
                val rx = rxMap[dx]
                val sx: Int
                val sy: Int
                when (rot) {
                    0 -> {
                        sx = rx
                        sy = ry
                    }
                    90 -> {
                        sx = ry
                        sy = src.height - 1 - rx
                    }
                    180 -> {
                        sx = src.width - 1 - rx
                        sy = src.height - 1 - ry
                    }
                    else -> { // 270
                        sx = src.width - 1 - ry
                        sy = rx
                    }
                }
                yOut[dstRow + dx] = src.y[sy * src.width + sx]
                if (writeChromaRow && (dx and 1) == 0) {
                    val srcCIdx = (sy shr 1) * srcCW + (sx shr 1)
                    val dstCIdx = dstCRow + (dx shr 1)
                    uOut[dstCIdx] = src.u[srcCIdx]
                    vOut[dstCIdx] = src.v[srcCIdx]
                }
            }
        }

        return Yuv420Frame(dstWidth, dstHeight, yOut, uOut, vOut)
    }

    /**
     * Writes planar YUV 4:2:0 data into target Android `Image.Plane` ByteBuffers respecting
     * exact [rowStride] and [pixelStride] (handles planar I420 and semi-planar NV12/NV21).
     */
    fun writeYuv420ToPlanes(
        yuv: Yuv420Frame,
        yOut: ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uOut: ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vOut: ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int,
    ) {
        writePlane(yuv.y, yuv.width, yuv.height, yOut, yRowStride, yPixelStride)
        writePlane(yuv.u, yuv.chromaWidth, yuv.chromaHeight, uOut, uRowStride, uPixelStride)
        writePlane(yuv.v, yuv.chromaWidth, yuv.chromaHeight, vOut, vRowStride, vPixelStride)
    }

    private fun writePlane(
        src: ByteArray,
        planeWidth: Int,
        planeHeight: Int,
        dst: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
    ) {
        val cap = dst.capacity()
        if (pixelStride == 1 && rowStride == planeWidth && cap >= planeWidth * planeHeight) {
            val dup = dst.duplicate()
            dup.clear()
            dup.put(src, 0, planeWidth * planeHeight)
            return
        }

        for (row in 0 until planeHeight) {
            val srcRowOffset = row * planeWidth
            val dstRowOffset = row * rowStride
            if (pixelStride == 1 && dstRowOffset + planeWidth <= cap) {
                val dup = dst.duplicate()
                dup.position(dstRowOffset)
                dup.put(src, srcRowOffset, planeWidth)
            } else {
                for (col in 0 until planeWidth) {
                    val dstIndex = dstRowOffset + col * pixelStride
                    if (dstIndex < cap) {
                        dst.put(dstIndex, src[srcRowOffset + col])
                    }
                }
            }
        }
    }

    /**
     * Extracts planar YUV 4:2:0 data from Android `Image.Plane` ByteBuffers (e.g., MediaCodec
     * COLOR_FormatYUV420Flexible output) respecting [rowStride], [pixelStride], and crop rect.
     */
    fun extractYuv420FromPlanes(
        width: Int,
        height: Int,
        yIn: ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uIn: ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vIn: ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int,
        cropLeft: Int = 0,
        cropTop: Int = 0,
    ): Yuv420Frame {
        val chromaW = (width + 1) / 2
        val chromaH = (height + 1) / 2
        val yOut = ByteArray(width * height)
        val uOut = ByteArray(chromaW * chromaH)
        val vOut = ByteArray(chromaW * chromaH)

        readPlane(yIn, yRowStride, yPixelStride, cropLeft, cropTop, width, height, yOut)
        readPlane(uIn, uRowStride, uPixelStride, cropLeft / 2, cropTop / 2, chromaW, chromaH, uOut)
        readPlane(vIn, vRowStride, vPixelStride, cropLeft / 2, cropTop / 2, chromaW, chromaH, vOut)

        return Yuv420Frame(width, height, yOut, uOut, vOut)
    }

    private fun readPlane(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        offsetX: Int,
        offsetY: Int,
        planeWidth: Int,
        planeHeight: Int,
        dst: ByteArray,
    ) {
        val cap = src.capacity()
        val dup = src.duplicate()
        for (row in 0 until planeHeight) {
            val srcRowBase = (row + offsetY) * rowStride + offsetX * pixelStride
            val dstRowBase = row * planeWidth
            if (pixelStride == 1 && srcRowBase + planeWidth <= cap) {
                dup.position(srcRowBase)
                dup.get(dst, dstRowBase, planeWidth)
            } else {
                for (col in 0 until planeWidth) {
                    val idx = srcRowBase + col * pixelStride
                    dst[dstRowBase + col] = if (idx in 0 until cap) dup.get(idx) else 0
                }
            }
        }
    }

    private fun clampByte(value: Int): Byte = value.coerceIn(0, 255).toByte()
}
