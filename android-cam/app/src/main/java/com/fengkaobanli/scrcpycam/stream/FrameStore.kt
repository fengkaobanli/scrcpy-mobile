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
    val publishedFrames: Long = 0L,
    val consumedFrames: Long = 0L,
    val filteredOutFrames: Long = 0L,
    val streamConnected: Boolean = false,
    val streamActive: Boolean = false,
    val streamCodec: String = "NONE",
    val streamWidth: Int = 0,
    val streamHeight: Int = 0,
    val streamFps: Float = 0f,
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
    val config: VirtualCamConfig = VirtualCamConfig(),
    val recamStatus: RecamRuntimeStatus = RecamRuntimeStatus(),
)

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

    private var fpsWindowStartMs: Long = 0L
    private var fpsWindowFrames: Int = 0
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
            currentFps = 0f
        }
        notifyListeners()
    }

    fun onClientDisconnected() {
        connected = false
        clientAddress = null
        lastPacketAtMs = 0L
        currentFps = 0f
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
        recordFrame(frame, now)
        return frame
    }

    fun publishYuvFrame(
        width: Int,
        height: Int,
        rotationQuarters: Int,
        mirrorHorizontal: Boolean,
        yuv420: YuvConverter.Yuv420Frame,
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
            codec = ScamProtocol.CODEC_H264,
            jpegBytes = null,
            yuv420 = yuv420,
        )
        recordFrame(frame, now)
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
        recordFrame(frame, now)
        return frame
    }

    private fun recordFrame(frame: RemoteFrame, now: Long) {
        lastPacketAtMs = now
        lastCodec = frame.codec
        latestFrameRef.set(frame)
        synchronized(statsLock) {
            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = now
            }
            fpsWindowFrames++
            val elapsed = now - fpsWindowStartMs
            if (elapsed >= 1000L) {
                currentFps = fpsWindowFrames * 1000f / elapsed.toFloat()
                fpsWindowStartMs = now
                fpsWindowFrames = 0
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
