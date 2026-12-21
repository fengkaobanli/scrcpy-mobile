package com.fengkaobanli.scrcpycam.stream

import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Lightweight client used inside hooked target app processes (and unit tests)
 * to probe virtual camera liveness and subscribe to live frames from 127.0.0.1:19528.
 */
class LoopbackRelayClient(
    private val host: String = LoopbackRelayProtocol.LOOPBACK_HOST,
    private val port: Int = LoopbackRelayProtocol.DEFAULT_RELAY_PORT,
) {
    /**
     * Fast non-blocking-friendly probe (<5ms typically, hard-capped by [timeoutMs]).
     * Returns null if the receiver service is stopped or unreachable.
     */
    fun queryStatus(timeoutMs: Int = 150): LoopbackRelayProtocol.StatusResponse? {
        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                out.write(LoopbackRelayProtocol.CMD_STATUS.toInt())
                out.flush()
                LoopbackRelayProtocol.readStatusResponse(BufferedInputStream(socket.getInputStream(), 64))
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Opens a streaming subscription to the local relay server and invokes [onMessage]
     * for every received frame or INACTIVE notification until [shouldContinue] returns false
     * or the connection closes.
     */
    fun subscribe(
        connectTimeoutMs: Int = 300,
        readTimeoutMs: Int = 2000,
        shouldContinue: () -> Boolean,
        onSocketOpened: ((Socket) -> Unit)? = null,
        onMessage: (LoopbackRelayProtocol.RelayFrameMessage) -> Unit,
    ) {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            onSocketOpened?.invoke(socket)
            val out = socket.getOutputStream()
            out.write(LoopbackRelayProtocol.CMD_SUBSCRIBE_FRAMES.toInt())
            out.flush()

            val input = BufferedInputStream(socket.getInputStream(), 65536)
            while (shouldContinue()) {
                val msg = try {
                    LoopbackRelayProtocol.readRelayFrame(input) ?: break
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                onMessage(msg)
            }
        }
    }
}
