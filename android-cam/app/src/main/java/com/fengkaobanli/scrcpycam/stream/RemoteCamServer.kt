package com.fengkaobanli.scrcpycam.stream

import android.util.Log
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * TCP server listening on `0.0.0.0:<port>` (default 19527) for SCAM v1 video streams
 * pushed by iOS Scrcpy Remote.
 *
 * Enforces single active client semantics (a newer connection cleanly replaces any stale one)
 * and marks the stream inactive if disconnected or idle for >3000ms.
 */
class RemoteCamServer(
    private val frameStore: FrameStore,
    private val listenPort: Int = ScamProtocol.DEFAULT_PORT,
    private val onStatusChanged: () -> Unit = {},
) {
    companion object {
        private const val TAG = "ScrcpyCam-Server"
    }

    private val running = AtomicBoolean(false)
    private val activeClientSocket = AtomicReference<Socket?>(null)
    private val h264Decoder = H264Decoder()

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var watchdogThread: Thread? = null

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val ss = ServerSocket(listenPort, 4, InetAddress.getByName("0.0.0.0")).apply {
            reuseAddress = true
        }
        serverSocket = ss
        Log.i(TAG, "Listening for SCAM v1 stream on 0.0.0.0:$listenPort")

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = ScamProtocol.IDLE_TIMEOUT_MS.toInt()
                    replaceClient(client)
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.w(TAG, "Accept error: ${t.message}")
                    }
                }
            }
        }, "RemoteCam-Accept").apply {
            isDaemon = true
            start()
        }

        watchdogThread = Thread({
            var wasActive = false
            while (running.get()) {
                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {
                    break
                }
                val nowActive = frameStore.isStreamActive()
                if (wasActive && !nowActive) {
                    Log.i(TAG, "Stream idle timeout (>3000ms); restoring physical camera")
                    frameStore.notifyListeners()
                    onStatusChanged()
                }
                wasActive = nowActive
            }
        }, "RemoteCam-Watchdog").apply {
            isDaemon = true
            start()
        }
        onStatusChanged()
    }

    private fun replaceClient(newClient: Socket) {
        val old = activeClientSocket.getAndSet(newClient)
        if (old != null) {
            Log.i(TAG, "Replacing previous sender ${old.remoteSocketAddress} with ${newClient.remoteSocketAddress}")
            try {
                old.close()
            } catch (_: Throwable) {
            }
        }
        Thread({
            handleClientLoop(newClient)
        }, "RemoteCam-Client").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClientLoop(socket: Socket) {
        val remoteAddr = socket.inetAddress?.hostAddress ?: "unknown"
        Log.i(TAG, "iOS sender connected: $remoteAddr")
        h264Decoder.reset()
        frameStore.onClientConnected(remoteAddr)
        onStatusChanged()

        try {
            val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
            while (running.get() && activeClientSocket.get() === socket) {
                val packet = try {
                    ScamProtocol.readPacket(input) ?: break
                } catch (_: SocketTimeoutException) {
                    Log.w(TAG, "Client $remoteAddr timed out after ${ScamProtocol.IDLE_TIMEOUT_MS}ms")
                    break
                }

                val hdr = packet.header
                when (hdr.codec) {
                    ScamProtocol.CODEC_HEARTBEAT -> {
                        frameStore.onHeartbeat()
                    }

                    ScamProtocol.CODEC_JPEG -> {
                        if (packet.payload.isNotEmpty()) {
                            frameStore.publishJpegFrame(
                                width = hdr.width,
                                height = hdr.height,
                                rotationQuarters = hdr.rotationQuarters,
                                mirrorHorizontal = hdr.mirrorHorizontal,
                                jpegBytes = packet.payload,
                            )
                        }
                    }

                    ScamProtocol.CODEC_H264 -> {
                        val yuv = h264Decoder.decode(
                            annexBData = packet.payload,
                            width = hdr.width,
                            height = hdr.height,
                            ptsMs = hdr.ptsMs,
                            isConfigFlag = hdr.isConfig,
                        )
                        if (yuv != null) {
                            frameStore.publishYuvFrame(
                                width = yuv.width,
                                height = yuv.height,
                                rotationQuarters = hdr.rotationQuarters,
                                mirrorHorizontal = hdr.mirrorHorizontal,
                                yuv420 = yuv,
                            )
                        } else if (hdr.isConfig) {
                            // Still treat SPS/PPS config packet as liveness signal
                            frameStore.onHeartbeat()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get() && activeClientSocket.get() === socket) {
                Log.w(TAG, "Sender $remoteAddr stream ended: ${t.message}")
            }
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            if (activeClientSocket.compareAndSet(socket, null)) {
                h264Decoder.reset()
                frameStore.onClientDisconnected()
                onStatusChanged()
                Log.i(TAG, "iOS sender disconnected: $remoteAddr")
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val client = activeClientSocket.getAndSet(null)
        try {
            client?.close()
        } catch (_: Throwable) {
        }
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        watchdogThread?.interrupt()
        watchdogThread = null
        acceptThread = null
        h264Decoder.reset()
        frameStore.onClientDisconnected()
        onStatusChanged()
        Log.i(TAG, "RemoteCamServer stopped")
    }
}
