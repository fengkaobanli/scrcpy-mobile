package com.fengkaobanli.scrcpycam.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Bridges incoming SCAM v1 video frames to ReCam's local Annex-B TCP feeder (`127.0.0.1:27183`).
 *
 * Key guarantees:
 * - Strips SCAM v1 20-byte headers and feeds raw Annex-B H.264 NAL units directly.
 * - Caches latest SPS/PPS so every new TCP connection starts with complete SPS + PPS + IDR.
 * - Automatically detects resolution or SPS/PPS changes (e.g. iPhone camera switch / rotation)
 *   and performs a clean TCP reconnect to re-initialize ReCam's MediaCodec decoder without stalling.
 * - Supports lightweight JPEG -> H.264 hardware Surface encoding fallback, with a clear UI warning
 *   flag if hardware encoding is unavailable.
 * - Immediately closes the TCP bridge on disconnect, idle timeout, or master toggle bypass so
 *   `recam feed --no-test-pattern` restores the physical camera cleanly.
 */
class RecamTcpBridge(
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val onJpegWarningChanged: (Boolean) -> Unit = {},
) {
    companion object {
        private const val TAG = "ScrcpyCam-RecamBridge"
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 27183

        private const val NAL_TYPE_SPS = 7
        private const val NAL_TYPE_PPS = 8
        private const val NAL_TYPE_IDR = 5
        private const val CONNECT_TIMEOUT_MS = 350
        private const val RETRY_BACKOFF_MS = 250L

        private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }

    private var socket: Socket? = null
    private var output: BufferedOutputStream? = null

    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var sentSps: ByteArray? = null
    private var sentPps: ByteArray? = null
    private var sentWidth: Int = 0
    private var sentHeight: Int = 0
    private var streamInitializedOnSocket: Boolean = false
    private var lastConnectFailureMs: Long = 0L

    @Volatile
    var jpegFallbackWarning: Boolean = false
        private set

    private var jpegEncoder: JpegToH264BridgeEncoder? = null

    /**
     * Forwards a SCAM v1 H.264 Annex-B packet to `127.0.0.1:27183`.
     * Must only be called when virtual camera takeover is enabled.
     */
    @Synchronized
    fun onH264Packet(
        annexBData: ByteArray,
        width: Int,
        height: Int,
        isConfigFlag: Boolean,
        isKeyframeFlag: Boolean,
    ) {
        if (annexBData.isEmpty()) return
        setJpegWarning(false)
        releaseJpegEncoder()

        val nals = splitAnnexBNalUnits(annexBData)
        var pktSps: ByteArray? = null
        var pktPps: ByteArray? = null
        var hasIdr = isKeyframeFlag
        val vclAndOtherNals = ArrayList<ByteArray>(nals.size)

        for (nal in nals) {
            val body = stripStartCode(nal) ?: continue
            val nalType = body[0].toInt() and 0x1F
            when (nalType) {
                NAL_TYPE_SPS -> pktSps = normalizeAnnexBNal(body)
                NAL_TYPE_PPS -> pktPps = normalizeAnnexBNal(body)
                NAL_TYPE_IDR -> {
                    hasIdr = true
                    vclAndOtherNals.add(normalizeAnnexBNal(body))
                }
                else -> vclAndOtherNals.add(normalizeAnnexBNal(body))
            }
        }

        val spsChanged = pktSps != null && (cachedSps == null || !pktSps.contentEquals(cachedSps))
        val ppsChanged = pktPps != null && (cachedPps == null || !pktPps.contentEquals(cachedPps))
        if (pktSps != null) cachedSps = pktSps
        if (pktPps != null) cachedPps = pktPps

        val dimChanged = width > 0 && height > 0 &&
            sentWidth > 0 && sentHeight > 0 &&
            (width != sentWidth || height != sentHeight)

        val csdChangedWhileStreaming = streamInitializedOnSocket && (
            (pktSps != null && (sentSps == null || !pktSps.contentEquals(sentSps))) ||
                (pktPps != null && (sentPps == null || !pktPps.contentEquals(sentPps))) ||
                dimChanged
            )

        if (csdChangedWhileStreaming) {
            Log.i(
                TAG,
                "Format/CSD changed (${sentWidth}x${sentHeight} -> ${width}x${height}, " +
                    "spsChanged=$spsChanged ppsChanged=$ppsChanged); reconnecting ReCam TCP $host:$port",
            )
            closeSocketOnly()
        }

        // If this packet is pure config (SPS/PPS only), cache it and wait for the upcoming IDR frame.
        if (vclAndOtherNals.isEmpty() && isConfigFlag) {
            return
        }

        val sps = cachedSps ?: return
        val pps = cachedPps ?: return

        if (!streamInitializedOnSocket) {
            // Wait for an IDR/keyframe when starting or re-synchronizing a TCP session so decoder starts cleanly.
            if (!hasIdr && vclAndOtherNals.isNotEmpty()) {
                return
            }
            if (!ensureConnected()) return
            try {
                val out = output ?: return
                out.write(sps)
                out.write(pps)
                for (nal in vclAndOtherNals) {
                    out.write(nal)
                }
                out.flush()
                sentSps = sps.copyOf()
                sentPps = pps.copyOf()
                if (width > 0 && height > 0) {
                    sentWidth = width
                    sentHeight = height
                }
                streamInitializedOnSocket = true
                Log.i(TAG, "ReCam TCP bridge streaming started (${sentWidth}x${sentHeight})")
            } catch (t: Throwable) {
                Log.w(TAG, "ReCam TCP write failed on init: ${t.message}")
                closeSocketOnly()
            }
            return
        }

        // Steady-state streaming: forward VCL / SEI slices directly.
        if (vclAndOtherNals.isEmpty()) return
        try {
            val out = output ?: run {
                closeSocketOnly()
                return
            }
            for (nal in vclAndOtherNals) {
                out.write(nal)
            }
            out.flush()
        } catch (t: Throwable) {
            Log.w(TAG, "ReCam TCP write failed: ${t.message}")
            closeSocketOnly()
        }
    }

    /**
     * Lightweight compatibility bridge for SCAM v1 JPEG mode:
     * transcodes incoming JPEG frames to Annex-B H.264 via hardware Surface MediaCodec encoder
     * and forwards them to ReCam; raises [jpegFallbackWarning] if encoding is unavailable.
     */
    @Synchronized
    fun onJpegPacket(jpegBytes: ByteArray, width: Int, height: Int, ptsMs: Long) {
        if (jpegBytes.isEmpty()) return
        val bmp = try {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val targetW = ((if (width > 0) width else bmp.width) and 0xFFFE).coerceIn(160, 1920)
            val targetH = ((if (height > 0) height else bmp.height) and 0xFFFE).coerceIn(120, 1080)
            val enc = ensureJpegEncoder(targetW, targetH)
            if (enc == null) {
                setJpegWarning(true)
                return
            }
            val encodedPackets = enc.encodeFrame(bmp, ptsMs)
            if (encodedPackets.isNotEmpty()) {
                setJpegWarning(false)
                for (pkt in encodedPackets) {
                    onH264Packet(
                        annexBData = pkt.data,
                        width = targetW,
                        height = targetH,
                        isConfigFlag = pkt.isConfig,
                        isKeyframeFlag = pkt.isKeyframe,
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "JPEG -> H.264 transcode error: ${t.message}")
            releaseJpegEncoder()
            setJpegWarning(true)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * Disconnects from ReCam immediately (used on client disconnect, idle timeout, or bypass toggle).
     */
    @Synchronized
    fun disconnectForPassthrough() {
        closeSocketOnly()
        releaseJpegEncoder()
        cachedSps = null
        cachedPps = null
        setJpegWarning(false)
    }

    @Synchronized
    fun close() {
        disconnectForPassthrough()
    }

    private fun ensureConnected(): Boolean {
        if (socket != null && socket?.isClosed == false && socket?.isConnected == true) {
            return true
        }
        val now = System.currentTimeMillis()
        if (now - lastConnectFailureMs < RETRY_BACKOFF_MS) return false

        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket = s
            output = BufferedOutputStream(s.getOutputStream(), 128 * 1024)
            streamInitializedOnSocket = false
            true
        } catch (t: Throwable) {
            lastConnectFailureMs = now
            Log.w(TAG, "Cannot connect ReCam feeder at $host:$port: ${t.message}")
            closeSocketOnly()
            false
        }
    }

    private fun closeSocketOnly() {
        streamInitializedOnSocket = false
        sentSps = null
        sentPps = null
        sentWidth = 0
        sentHeight = 0
        try {
            output?.flush()
        } catch (_: Throwable) {
        }
        output = null
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }

    private fun setJpegWarning(warn: Boolean) {
        if (jpegFallbackWarning != warn) {
            jpegFallbackWarning = warn
            onJpegWarningChanged(warn)
        }
    }

    private fun ensureJpegEncoder(w: Int, h: Int): JpegToH264BridgeEncoder? {
        val current = jpegEncoder
        if (current != null && current.width == w && current.height == h) return current
        releaseJpegEncoder()
        return try {
            JpegToH264BridgeEncoder(w, h).also { jpegEncoder = it }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to initialize JPEG->H.264 encoder (${w}x${h}): ${t.message}")
            null
        }
    }

    private fun releaseJpegEncoder() {
        try {
            jpegEncoder?.release()
        } catch (_: Throwable) {
        }
        jpegEncoder = null
    }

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

    private fun stripStartCode(nal: ByteArray): ByteArray? {
        if (nal.size <= 3) return null
        val start = when {
            nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 0 && nal[3].toInt() == 1 -> 4
            nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 1 -> 3
            else -> 0
        }
        if (start >= nal.size) return null
        return if (start == 0) nal else nal.copyOfRange(start, nal.size)
    }

    private fun normalizeAnnexBNal(body: ByteArray): ByteArray {
        val out = ByteArray(START_CODE_4.size + body.size)
        System.arraycopy(START_CODE_4, 0, out, 0, START_CODE_4.size)
        System.arraycopy(body, 0, out, START_CODE_4.size, body.size)
        return out
    }

    private data class EncodedChunk(val data: ByteArray, val isConfig: Boolean, val isKeyframe: Boolean)

    private class JpegToH264BridgeEncoder(val width: Int, val height: Int) {
        private val codec: MediaCodec
        private val inputSurface: Surface
        private val bufferInfo = MediaCodec.BufferInfo()
        private var frameIndex = 0L

        init {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4).coerceIn(1_500_000, 6_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                try {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                } catch (_: Throwable) {
                }
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()
        }

        fun encodeFrame(bitmap: Bitmap, ptsMs: Long): List<EncodedChunk> {
            val canvas = inputSurface.lockCanvas(null)
            try {
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), null)
            } finally {
                inputSurface.unlockCanvasAndPost(canvas)
            }
            frameIndex++
            val result = ArrayList<EncodedChunk>(2)
            var loops = 0
            while (loops < 6) {
                loops++
                val idx = codec.dequeueOutputBuffer(bufferInfo, if (loops == 1) 15_000L else 0L)
                if (idx >= 0) {
                    try {
                        val outBuf = codec.getOutputBuffer(idx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val bytes = ByteArray(bufferInfo.size)
                            outBuf.get(bytes)
                            val isCfg = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            result.add(EncodedChunk(bytes, isCfg, isKey))
                        }
                    } finally {
                        codec.releaseOutputBuffer(idx, false)
                    }
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                }
            }
            return result
        }

        fun release() {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
            try {
                inputSurface.release()
            } catch (_: Throwable) {
            }
        }
    }
}
