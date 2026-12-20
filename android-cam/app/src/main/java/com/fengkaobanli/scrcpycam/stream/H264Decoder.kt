package com.fengkaobanli.scrcpycam.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer

/**
 * Hardware H.264 Annex-B decoder using [MediaCodec] configured for
 * [MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible] image output.
 *
 * Automatically parses SPS (NAL type 7) and PPS (NAL type 8) units from incoming Annex-B
 * payloads and initializes/reconfigures the codec whenever dimensions or parameter sets change.
 */
class H264Decoder {
    companion object {
        private const val TAG = "ScrcpyCam-H264"
        private const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
        private const val QTI_HEVC_LOW_LATENCY = "c2.qti.hevc.decoder.low_latency"
        private const val NAL_TYPE_SPS = 7
        private const val NAL_TYPE_PPS = 8
        private const val NAL_TYPE_IDR = 5
        private const val HEVC_NAL_VPS = 32
        private const val HEVC_NAL_SPS = 33
        private const val HEVC_NAL_PPS = 34
    }

    private var codec: MediaCodec? = null
    private var configuredMime: String = MIME_AVC
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var lastVps: ByteArray? = null
    private var lastSps: ByteArray? = null
    private var lastPps: ByteArray? = null
    private var configured: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()

    @Synchronized
    fun decode(
        annexBData: ByteArray,
        width: Int,
        height: Int,
        ptsMs: Long,
        isConfigFlag: Boolean,
        isHevc: Boolean = false,
    ): YuvConverter.Yuv420Frame? {
        if (annexBData.isEmpty()) return null

        val targetMime = if (isHevc) MIME_HEVC else MIME_AVC
        if (configured && configuredMime != targetMime) {
            reset()
        }

        val nalUnits = splitAnnexBNalUnits(annexBData)
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var hasVclSlice = false

        for (nal in nalUnits) {
            if (nal.size <= 4) continue
            val startCodeLen = if (nal[2].toInt() == 1) 3 else 4
            if (isHevc) {
                if (startCodeLen + 2 > nal.size) continue
                val nalType = (nal[startCodeLen].toInt() ushr 1) and 0x3F
                when (nalType) {
                    HEVC_NAL_VPS -> vps = nal
                    HEVC_NAL_SPS -> sps = nal
                    HEVC_NAL_PPS -> pps = nal
                    in 0..31 -> hasVclSlice = true
                }
            } else {
                if (startCodeLen >= nal.size) continue
                val nalType = nal[startCodeLen].toInt() and 0x1F
                when (nalType) {
                    NAL_TYPE_SPS -> sps = nal
                    NAL_TYPE_PPS -> pps = nal
                    1, 2, 3, 4, NAL_TYPE_IDR -> hasVclSlice = true
                }
            }
        }

        val vpsChanged = vps != null && (lastVps == null || !vps.contentEquals(lastVps))
        val spsChanged = sps != null && (lastSps == null || !sps.contentEquals(lastSps))
        val ppsChanged = pps != null && (lastPps == null || !pps.contentEquals(lastPps))
        if (vps != null) lastVps = vps
        if (sps != null) lastSps = sps
        if (pps != null) lastPps = pps

        val targetW = if (width > 0) width else configuredWidth.coerceAtLeast(640)
        val targetH = if (height > 0) height else configuredHeight.coerceAtLeast(480)
        val sizeChanged = (targetW != configuredWidth || targetH != configuredHeight)

        if (!configured || sizeChanged || vpsChanged || spsChanged || ppsChanged) {
            val curVps = lastVps
            val curSps = lastSps
            val curPps = lastPps
            if (isHevc) {
                if (curVps != null && curSps != null && curPps != null) {
                    reconfigureHevc(targetW, targetH, curVps + curSps + curPps)
                } else if (!configured && !isConfigFlag) {
                    return null
                }
            } else if (curSps != null && curPps != null) {
                reconfigure(targetW, targetH, curSps, curPps)
            } else if (!configured && !isConfigFlag) {
                // Wait for first SPS+PPS before initializing codec
                return null
            }
        }

        val mc = codec ?: return null
        if (!hasVclSlice && isConfigFlag) {
            // Config-only packet already applied via csd-0 / csd-1
            return null
        }

        return try {
            val inputIndex = mc.dequeueInputBuffer(10_000L)
            if (inputIndex >= 0) {
                val inputBuf = mc.getInputBuffer(inputIndex)
                if (inputBuf != null) {
                    inputBuf.clear()
                    if (inputBuf.remaining() >= annexBData.size) {
                        inputBuf.put(annexBData)
                        mc.queueInputBuffer(
                            inputIndex,
                            0,
                            annexBData.size,
                            ptsMs * 1000L,
                            0,
                        )
                    } else {
                        mc.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                    }
                }
            }

            var latestFrame: YuvConverter.Yuv420Frame? = null
            var pendingOut = -1
            var loops = 0
            while (loops < 8) {
                loops++
                val outIndex = mc.dequeueOutputBuffer(bufferInfo, if (loops == 1) 12_000L else 0L)
                if (outIndex >= 0) {
                    if (pendingOut >= 0) {
                        mc.releaseOutputBuffer(pendingOut, false)
                    }
                    pendingOut = outIndex
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmt = mc.outputFormat
                    Log.i(TAG, "Decoder output format changed: $fmt")
                } else {
                    break
                }
            }
            if (pendingOut >= 0) {
                try {
                    val image = mc.getOutputImage(pendingOut)
                    if (image != null) {
                        try {
                            val crop = image.cropRect
                            val planes = image.planes
                            if (planes.size >= 3) {
                                latestFrame = YuvConverter.extractYuv420FromPlanes(
                                    width = crop.width(),
                                    height = crop.height(),
                                    yIn = planes[0].buffer,
                                    yRowStride = planes[0].rowStride,
                                    yPixelStride = planes[0].pixelStride,
                                    uIn = planes[1].buffer,
                                    uRowStride = planes[1].rowStride,
                                    uPixelStride = planes[1].pixelStride,
                                    vIn = planes[2].buffer,
                                    vRowStride = planes[2].rowStride,
                                    vPixelStride = planes[2].pixelStride,
                                    cropLeft = crop.left,
                                    cropTop = crop.top,
                                )
                            }
                        } finally {
                            image.close()
                        }
                    }
                } finally {
                    mc.releaseOutputBuffer(pendingOut, false)
                }
            }
            latestFrame
        } catch (t: Throwable) {
            Log.w(TAG, "MediaCodec decode error, resetting decoder: ${t.message}")
            reset()
            null
        }
    }

    private fun reconfigure(width: Int, height: Int, sps: ByteArray, pps: ByteArray) {
        releaseCodecOnly()
        fun tryStart(lowLatency: Boolean): MediaCodec? {
            var mc: MediaCodec? = null
            return try {
                val format = MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    )
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height * 3 / 2, 4 * 1024 * 1024))
                    setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    if (lowLatency) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                    }
                }
                mc = MediaCodec.createDecoderByType(MIME_AVC)
                mc.configure(format, null, null, 0)
                mc.start()
                mc
            } catch (t: Throwable) {
                try {
                    mc?.release()
                } catch (_: Throwable) {
                }
                null
            }
        }

        val lowLatencyMc = tryStart(lowLatency = true)
        val started = lowLatencyMc ?: tryStart(lowLatency = false)
        if (started != null) {
            codec = started
            configuredMime = MIME_AVC
            configuredWidth = width
            configuredHeight = height
            configured = true
            Log.i(
                TAG,
                "Initialized H.264 MediaCodec decoder ${width}x${height} (low-latency=${lowLatencyMc != null})",
            )
        } else {
            Log.e(TAG, "Failed to configure H.264 decoder ${width}x${height}")
            releaseCodecOnly()
        }
    }

    private fun reconfigureHevc(width: Int, height: Int, csd0: ByteArray) {
        releaseCodecOnly()
        fun tryStart(codecName: String?, lowLatency: Boolean): MediaCodec? {
            var mc: MediaCodec? = null
            return try {
                val format = MediaFormat.createVideoFormat(MIME_HEVC, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    )
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height * 3 / 2, 4 * 1024 * 1024))
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                    if (lowLatency) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                    }
                }
                mc = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(MIME_HEVC)
                }
                mc.configure(format, null, null, 0)
                mc.start()
                mc
            } catch (_: Throwable) {
                try {
                    mc?.release()
                } catch (_: Throwable) {
                }
                null
            }
        }

        val started = tryStart(QTI_HEVC_LOW_LATENCY, lowLatency = true)
            ?: tryStart(QTI_HEVC_LOW_LATENCY, lowLatency = false)
            ?: tryStart(null, lowLatency = true)
            ?: tryStart(null, lowLatency = false)
        if (started != null) {
            codec = started
            configuredMime = MIME_HEVC
            configuredWidth = width
            configuredHeight = height
            configured = true
            Log.i(TAG, "Initialized H.265 MediaCodec decoder ${width}x${height} (${started.name})")
        } else {
            Log.e(TAG, "Failed to configure H.265 decoder ${width}x${height}")
            releaseCodecOnly()
        }
    }

    @Synchronized
    fun reset() {
        releaseCodecOnly()
        lastVps = null
        lastSps = null
        lastPps = null
    }

    private fun releaseCodecOnly() {
        configured = false
        val mc = codec
        codec = null
        if (mc != null) {
            try {
                mc.stop()
            } catch (_: Throwable) {
            }
            try {
                mc.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Splits an Annex-B bitstream into individual NAL units (each retaining its 3- or 4-byte start code).
     */
    internal fun splitAnnexBNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>(4)
        var i = 0
        val n = data.size
        while (i + 3 < n) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 3 < n && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return listOf(data)
        val result = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val from = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else n
            if (to > from) {
                result.add(data.copyOfRange(from, to))
            }
        }
        return result
    }
}
