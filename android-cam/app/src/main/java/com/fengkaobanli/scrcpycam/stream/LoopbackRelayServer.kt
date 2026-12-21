package com.fengkaobanli.scrcpycam.stream

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Localhost-only (127.0.0.1) TCP relay server running inside [RemoteCamForegroundService].
 *
 * Serves two ultra-fast endpoints over a single port (default 19528):
 * - [LoopbackRelayProtocol.CMD_STATUS]: immediate <5ms active/inactive probe for transparent bypass.
 * - [LoopbackRelayProtocol.CMD_SUBSCRIBE_FRAMES]: latest-frame streaming (auto-drops stale frames).
 */
class LoopbackRelayServer(
    private val frameStore: FrameStore,
    private val port: Int = LoopbackRelayProtocol.DEFAULT_RELAY_PORT,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var clientExecutor: ExecutorService? = null
    private val activeSockets = CopyOnWriteArraySet<Socket>()
    private val frameSignal = Object()

    private val storeListener: () -> Unit = {
        synchronized(frameSignal) {
            frameSignal.notifyAll()
        }
    }

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val bindAddr = InetAddress.getByName(LoopbackRelayProtocol.LOOPBACK_HOST)
        val ss = ServerSocket(port, 16, bindAddr).apply {
            reuseAddress = true
        }
        serverSocket = ss
        clientExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "LoopbackRelay-Client").apply { isDaemon = true }
        }
        frameStore.addListener(storeListener)

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    activeSockets.add(client)
                    clientExecutor?.execute { handleClient(client) }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "LoopbackRelay-Accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        frameStore.removeListener(storeListener)
        synchronized(frameSignal) {
            frameSignal.notifyAll()
        }
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        for (sock in activeSockets) {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
        activeSockets.clear()
        clientExecutor?.shutdownNow()
        clientExecutor = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
                sock.soTimeout = 1000
                val input = BufferedInputStream(sock.getInputStream(), 64)
                val output = BufferedOutputStream(sock.getOutputStream(), 65536)
                val cmd = input.read()
                if (cmd < 0) return

                when (cmd.toByte()) {
                    LoopbackRelayProtocol.CMD_STATUS -> {
                        val cfg = frameStore.getConfig()
                        val rotQuarters = if (cfg.rotationOverrideDegrees == VirtualCamConfig.ROTATION_AUTO) {
                            -1
                        } else {
                            (YuvConverter.normalizeRotationDegrees(cfg.rotationOverrideDegrees) / 90) and 0x03
                        }
                        LoopbackRelayProtocol.writeStatusResponse(
                            output,
                            LoopbackRelayProtocol.StatusResponse(
                                active = frameStore.isStreamActive(),
                                rotationOverrideQuarters = rotQuarters,
                                mirrorOverride = cfg.mirrorHorizontal,
                                lensFilter = cfg.lensFilter,
                            ),
                        )
                    }

                    LoopbackRelayProtocol.CMD_SUBSCRIBE_FRAMES -> {
                        streamFramesToSubscriber(output)
                    }
                }
            }
        } catch (_: Throwable) {
            // Subscriber disconnected or closed; clean exit
        } finally {
            activeSockets.remove(socket)
        }
    }

    private fun streamFramesToSubscriber(output: BufferedOutputStream) {
        var lastSentSeq = -1L
        var lastSentActive: Boolean? = null
        var lastConfigSnapshot: VirtualCamConfig? = null

        while (running.get()) {
            val active = frameStore.isStreamActive()
            val cfg = frameStore.getConfig()
            val frame = frameStore.getLatestFrame()

            if (!active) {
                if (lastSentActive != false) {
                    LoopbackRelayProtocol.writeRelayFrame(
                        output,
                        LoopbackRelayProtocol.RelayFrameMessage(
                            msgType = LoopbackRelayProtocol.MSG_INACTIVE,
                            mirrorHorizontal = cfg.mirrorHorizontal,
                            rotationQuarters = 0,
                            width = 0,
                            height = 0,
                            frameSeq = 0L,
                            payload = ByteArray(0),
                            lensFilter = cfg.lensFilter,
                        ),
                    )
                    lastSentActive = false
                    lastConfigSnapshot = cfg
                }
            } else if (frame != null && (frame.seq != lastSentSeq || lastSentActive != true || cfg != lastConfigSnapshot)) {
                val msg = buildRelayMessage(frame, cfg)
                if (msg != null) {
                    LoopbackRelayProtocol.writeRelayFrame(output, msg)
                    lastSentSeq = frame.seq
                    lastSentActive = true
                    lastConfigSnapshot = cfg
                }
            }

            synchronized(frameSignal) {
                if (!running.get()) return
                val nextActive = frameStore.isStreamActive()
                val nextFrame = frameStore.getLatestFrame()
                val nextCfg = frameStore.getConfig()
                val hasUpdate = (nextActive != lastSentActive) ||
                    (nextActive && nextFrame != null && (nextFrame.seq != lastSentSeq || nextCfg != lastConfigSnapshot))
                if (!hasUpdate) {
                    frameSignal.wait(250L)
                }
            }
        }
    }

    private fun buildRelayMessage(
        frame: RemoteFrame,
        cfg: VirtualCamConfig,
    ): LoopbackRelayProtocol.RelayFrameMessage? {
        val resolvedRotation = cfg.resolveRotationQuarters(frame.senderRotationQuarters)
        val resolvedMirror = cfg.resolveMirror(frame.senderMirror)

        val jpeg = frame.jpegBytes
        if (jpeg != null) {
            return LoopbackRelayProtocol.RelayFrameMessage(
                msgType = LoopbackRelayProtocol.MSG_FRAME_JPEG,
                mirrorHorizontal = resolvedMirror,
                rotationQuarters = resolvedRotation,
                width = frame.width,
                height = frame.height,
                frameSeq = frame.seq,
                payload = jpeg,
                lensFilter = cfg.lensFilter,
            )
        }

        val yuv = frame.yuv420
        if (yuv != null) {
            return LoopbackRelayProtocol.RelayFrameMessage(
                msgType = LoopbackRelayProtocol.MSG_FRAME_YUV420_PLANAR,
                mirrorHorizontal = resolvedMirror,
                rotationQuarters = resolvedRotation,
                width = yuv.width,
                height = yuv.height,
                frameSeq = frame.seq,
                payload = yuv.toPackedI420(),
                lensFilter = cfg.lensFilter,
            )
        }
        return null
    }
}
