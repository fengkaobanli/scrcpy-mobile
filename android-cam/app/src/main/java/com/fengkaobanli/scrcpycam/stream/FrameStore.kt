package com.fengkaobanli.scrcpycam.stream

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Virtual camera backend engine selection.
 */
enum class VirtualCamEngine(val prefValue: String) {
    /** Root-level cameraserver hook powered by ReCam (zero app injection, anti-risk-control). */
    SYSTEM_RECAM("system_recam"),

    /** Legacy LSPosed per-app Camera1/Camera2/CameraX hook. */
    LSPOSED("lsposed");

    companion object {
        fun fromPrefValue(value: String?): VirtualCamEngine {
            return entries.firstOrNull { it.prefValue == value } ?: SYSTEM_RECAM
        }
    }
}

/**
 * Lens takeover scope applied to both ReCam and LSPosed engines.
 */
enum class LensFilterMode(val wireValue: String, val protocolCode: Int) {
    ALL("all", 0),
    FRONT_ONLY("front", 1),
    BACK_ONLY("back", 2);

    fun matchesLensFacing(isFront: Boolean?): Boolean {
        return when (this) {
            ALL -> true
            FRONT_ONLY -> isFront == true
            BACK_ONLY -> isFront == false
        }
    }

    companion object {
        fun fromWireValue(value: String?): LensFilterMode {
            return entries.firstOrNull { it.wireValue == value } ?: ALL
        }

        fun fromProtocolCode(code: Int): LensFilterMode {
            return entries.firstOrNull { it.protocolCode == code } ?: ALL
        }
    }
}

data class RecamRuntimeStatus(
    val rootAvailable: Boolean = false,
    val injected: Boolean = false,
    val active: Boolean = false,
    val hooksInstalled: Int = 0,
    val feederRunning: Boolean = false,
    val lensFilter: LensFilterMode = LensFilterMode.ALL,
    val substituteEnabled: Boolean = true,
    val hapticSyncEnabled: Boolean = true,
    val publishedFrames: Long = 0L,
    val consumedFrames: Long = 0L,
    val filteredOutFrames: Long = 0L,
    val streamConnected: Boolean = false,
    val streamActive: Boolean = false,
    val streamCodec: String = "NONE",
    val streamWidth: Int = 0,
    val streamHeight: Int = 0,
    val streamFps: Float = 0f,
    val streamBitrateKbps: Int = 0,
    val clientIp: String? = null,
    val jpegFallbackWarning: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * User-configurable virtual camera settings shared between UI, receiver service, and loopback relay.
 */
data class VirtualCamConfig(
    val enabled: Boolean = true,
    val listenPort: Int = ScamProtocol.DEFAULT_PORT,
    /** -1 = Auto (use sender rotation), otherwise 0, 90, 180, 270 clockwise. */
    val rotationOverrideDegrees: Int = ROTATION_AUTO,
    val mirrorHorizontal: Boolean = false,
    val engine: VirtualCamEngine = VirtualCamEngine.SYSTEM_RECAM,
    val lensFilter: LensFilterMode = LensFilterMode.ALL,
    val hapticSyncEnabled: Boolean = true,
) {
    fun resolveRotationQuarters(senderRotationQuarters: Int): Int {
        return if (rotationOverrideDegrees == ROTATION_AUTO) {
            senderRotationQuarters and 0x03
        } else {
            (YuvConverter.normalizeRotationDegrees(rotationOverrideDegrees) / 90) and 0x03
        }
    }

    fun resolveMirror(senderMirror: Boolean): Boolean = senderMirror xor mirrorHorizontal

    companion object {
        const val ROTATION_AUTO = -1
    }
}

/**
 * Latest decoded remote frame ready for both local UI preview and cross-process loopback relay.
 */
data class RemoteFrame(
    val seq: Long,
    val receivedAtMs: Long,
    val width: Int,
    val height: Int,
    val senderRotationQuarters: Int,
    val senderMirror: Boolean,
    val codec: Byte,
    /** Raw JPEG bytes when codec == CODEC_JPEG, null otherwise. */
    val jpegBytes: ByteArray? = null,
    /** Planar YUV 4:2:0 when codec == CODEC_H264 (or pre-decoded), null if JPEG-only. */
    val yuv420: YuvConverter.Yuv420Frame? = null,
)

data class StreamStatusSnapshot(
    val serviceRunning: Boolean = false,
    val listenPort: Int = ScamProtocol.DEFAULT_PORT,
    val clientConnected: Boolean = false,
    val clientAddress: String? = null,
    val streamActive: Boolean = false,
    val codecName: String = "NONE",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Float = 0f,
    val bitrateKbps: Int = 0,
    val config: VirtualCamConfig = VirtualCamConfig(),
    val recamStatus: RecamRuntimeStatus = RecamRuntimeStatus(),
) {
    fun formattedBitrate(): String? = formatBitrateKbps(bitrateKbps)

    companion object {
        fun formatBitrateKbps(kbps: Int): String? {
            if (kbps <= 0) return null
            return if (kbps >= 1000) {
                String.format(java.util.Locale.US, "%.1f Mbps", kbps / 1000f)
            } else {
                "$kbps kbps"
            }
        }
    }
}

/**
 * Thread-safe repository for the latest decoded remote camera frame, stream liveness,
 * and virtual camera configuration.
 */
class FrameStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val frameSeq = AtomicLong(0L)
    private val latestFrameRef = AtomicReference<RemoteFrame?>(null)
    private val configRef = AtomicReference(VirtualCamConfig())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var connected: Boolean = false

    @Volatile
    private var clientAddress: String? = null

    @Volatile
    private var lastPacketAtMs: Long = 0L

    @Volatile
    private var lastCodec: Byte = 0

    @Volatile
    private var currentFps: Float = 0f

    @Volatile
    private var currentBitrateKbps: Int = 0

    private var fpsWindowStartMs: Long = 0L
    private var fpsWindowFrames: Int = 0
    private var bitrateWindowBytes: Long = 0L
    private val statsLock = Any()

    fun getConfig(): VirtualCamConfig = configRef.get()

    fun updateConfig(newConfig: VirtualCamConfig) {
        configRef.set(newConfig)
        notifyListeners()
    }

    fun onClientConnected(address: String) {
        connected = true
        clientAddress = address
        lastPacketAtMs = clockMs()
        synchronized(statsLock) {
            fpsWindowStartMs = lastPacketAtMs
            fpsWindowFrames = 0
            bitrateWindowBytes = 0L
            currentFps = 0f
            currentBitrateKbps = 0
        }
        notifyListeners()
    }

    fun onClientDisconnected() {
        connected = false
        clientAddress = null
        lastPacketAtMs = 0L
        currentFps = 0f
        currentBitrateKbps = 0
        notifyListeners()
    }

    fun onHeartbeat() {
        lastPacketAtMs = clockMs()
        notifyListeners()
    }

    fun publishJpegFrame(
        width: Int,
        height: Int,
        rotationQuarters: Int,
        mirrorHorizontal: Boolean,
        jpegBytes: ByteArray,
        wireBytes: Int = ScamProtocol.HEADER_SIZE + jpegBytes.size,
    ): RemoteFrame {
        val now = clockMs()
        val seq = frameSeq.incrementAndGet()
        val frame = RemoteFrame(
            seq = seq,
            receivedAtMs = now,
            width = width,
            height = height,
            senderRotationQuarters = rotationQuarters and 0x03,
            senderMirror = mirrorHorizontal,
            codec = ScamProtocol.CODEC_JPEG,
            jpegBytes = jpegBytes,
            yuv420 = null,
        )
        recordFrame(frame, now, wireBytes)
        return frame
    }

    fun publishYuvFrame(
        width: Int,
        height: Int,
        rotationQuarters: Int,
        mirrorHorizontal: Boolean,
        yuv420: YuvConverter.Yuv420Frame,
        codec: Byte = ScamProtocol.CODEC_H264,
        wireBytes: Int = 0,
    ): RemoteFrame {
        val now = clockMs()
        val seq = frameSeq.incrementAndGet()
        val frame = RemoteFrame(
            seq = seq,
            receivedAtMs = now,
            width = width,
            height = height,
            senderRotationQuarters = rotationQuarters and 0x03,
            senderMirror = mirrorHorizontal,
            codec = codec,
            jpegBytes = null,
            yuv420 = yuv420,
        )
        recordFrame(frame, now, wireBytes)
        return frame
    }

    /**
     * Records liveness, resolution, and FPS for direct pass-through streams (e.g. ReCam H.264 bridge
     * when local UI preview is hidden) without incurring redundant local MediaCodec decoding.
     */
    fun recordStreamPassThroughFrame(
        width: Int,
        height: Int,
        rotationQuarters: Int,
        mirrorHorizontal: Boolean,
        codec: Byte,
        wireBytes: Int = 0,
    ): RemoteFrame {
        val now = clockMs()
        val seq = frameSeq.incrementAndGet()
        val frame = RemoteFrame(
            seq = seq,
            receivedAtMs = now,
            width = width,
            height = height,
            senderRotationQuarters = rotationQuarters and 0x03,
            senderMirror = mirrorHorizontal,
            codec = codec,
            jpegBytes = null,
            yuv420 = null,
        )
        recordFrame(frame, now, wireBytes)
        return frame
    }

    private fun recordFrame(frame: RemoteFrame, now: Long, wireBytes: Int = 0) {
        lastPacketAtMs = now
        lastCodec = frame.codec
        latestFrameRef.set(frame)
        synchronized(statsLock) {
            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = now
            }
            fpsWindowFrames++
            if (wireBytes > 0) {
                bitrateWindowBytes += wireBytes.toLong()
            }
            val elapsed = now - fpsWindowStartMs
            if (elapsed >= 1000L) {
                currentFps = fpsWindowFrames * 1000f / elapsed.toFloat()
                if (bitrateWindowBytes > 0L) {
                    currentBitrateKbps = ((bitrateWindowBytes * 8L) / elapsed).toInt()
                }
                fpsWindowStartMs = now
                fpsWindowFrames = 0
                bitrateWindowBytes = 0L
            }
        }
        notifyListeners()
    }

    fun getLatestFrame(): RemoteFrame? = latestFrameRef.get()

    /**
     * Returns true iff virtual camera takeover is enabled, a sender is connected,
     * and a frame or heartbeat arrived within [ScamProtocol.IDLE_TIMEOUT_MS] (3000ms).
     */
    fun isStreamActive(nowMs: Long = clockMs()): Boolean {
        val cfg = configRef.get()
        if (!cfg.enabled) return false
        if (!connected) return false
        val last = lastPacketAtMs
        if (last <= 0L) return false
        return (nowMs - last) <= ScamProtocol.IDLE_TIMEOUT_MS
    }

    fun snapshot(
        serviceRunning: Boolean,
        listenPort: Int,
        recamStatus: RecamRuntimeStatus = RecamRuntimeStatus(),
    ): StreamStatusSnapshot {
        val now = clockMs()
        val active = isStreamActive(now)
        val latest = latestFrameRef.get()
        val codecStr = when {
            !active -> "NONE"
            lastCodec == ScamProtocol.CODEC_H264 -> "H.264"
            lastCodec == ScamProtocol.CODEC_H265 -> "H.265"
            lastCodec == ScamProtocol.CODEC_RAW_NV12 -> "RAW NV12"
            lastCodec == ScamProtocol.CODEC_JPEG -> "JPEG"
            else -> "CONNECTED"
        }
        return StreamStatusSnapshot(
            serviceRunning = serviceRunning,
            listenPort = listenPort,
            clientConnected = connected,
            clientAddress = clientAddress,
            streamActive = active,
            codecName = codecStr,
            width = if (active) (latest?.width ?: 0) else 0,
            height = if (active) (latest?.height ?: 0) else 0,
            fps = if (active) currentFps else 0f,
            bitrateKbps = if (active) currentBitrateKbps else 0,
            config = configRef.get(),
            recamStatus = recamStatus,
        )
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyListeners() {
        for (l in listeners) {
            try {
                l()
            } catch (_: Throwable) {
            }
        }
    }
}
