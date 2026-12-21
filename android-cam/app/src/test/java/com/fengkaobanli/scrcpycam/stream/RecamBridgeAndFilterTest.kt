package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RecamBridgeAndFilterTest {

    @Test
    fun lensFilterMode_matchesFacingAccurately() {
        assertTrue(LensFilterMode.ALL.matchesLensFacing(true))
        assertTrue(LensFilterMode.ALL.matchesLensFacing(false))
        assertTrue(LensFilterMode.ALL.matchesLensFacing(null))

        assertTrue(LensFilterMode.FRONT_ONLY.matchesLensFacing(true))
        assertFalse(LensFilterMode.FRONT_ONLY.matchesLensFacing(false))
        assertFalse(LensFilterMode.FRONT_ONLY.matchesLensFacing(null))

        assertFalse(LensFilterMode.BACK_ONLY.matchesLensFacing(true))
        assertTrue(LensFilterMode.BACK_ONLY.matchesLensFacing(false))
        assertFalse(LensFilterMode.BACK_ONLY.matchesLensFacing(null))
    }

    @Test
    fun loopbackRelayProtocol_preservesLensFilterMode() {
        val store = FrameStore()
        store.onClientConnected("192.168.1.10")
        store.updateConfig(VirtualCamConfig(enabled = true, lensFilter = LensFilterMode.FRONT_ONLY))
        val server = LoopbackRelayServer(store, port = 0)
        server.start()
        try {
            val client = LoopbackRelayClient(port = server.boundPort)
            val status = client.queryStatus(timeoutMs = 500)!!
            assertTrue(status.active)
            assertEquals(LensFilterMode.FRONT_ONLY, status.lensFilter)

            store.updateConfig(VirtualCamConfig(enabled = true, lensFilter = LensFilterMode.BACK_ONLY))
            val status2 = client.queryStatus(timeoutMs = 500)!!
            assertEquals(LensFilterMode.BACK_ONLY, status2.lensFilter)
        } finally {
            server.stop()
        }
    }

    @Test
    fun recamTcpBridge_sendsCachedSpsPpsAndReconnectsOnResolutionChange() {
        val sessions = CopyOnWriteArrayList<ByteArray>()
        val twoSessionsReceived = CountDownLatch(2)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    val buf = ByteArrayOutputStream()
                    sock.use { s ->
                        val tmp = ByteArray(4096)
                        val ins = s.getInputStream()
                        while (true) {
                            val n = ins.read(tmp)
                            if (n < 0) break
                            buf.write(tmp, 0, n)
                        }
                    }
                    sessions.add(buf.toByteArray())
                    twoSessionsReceived.countDown()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        val bridge = RecamTcpBridge(host = "127.0.0.1", port = server.localPort)
        try {
            val sps1 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
            val pps1 = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
            val idr1 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x01, 0x02)
            val p1 = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x03)

            // 1. Separate config packet followed by IDR + P-frame
            bridge.onH264Packet(sps1 + pps1, 1280, 720, isConfigFlag = true, isKeyframeFlag = false)
            bridge.onH264Packet(idr1, 1280, 720, isConfigFlag = false, isKeyframeFlag = true)
            bridge.onH264Packet(p1, 1280, 720, isConfigFlag = false, isKeyframeFlag = false)

            // 2. Resolution / SPS change triggers automatic TCP reconnect with new SPS+PPS+IDR
            val sps2 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x28)
            val pps2 = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
            val idr2 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x09, 0x0A)
            bridge.onH264Packet(sps2 + pps2, 720, 1280, isConfigFlag = true, isKeyframeFlag = false)
            bridge.onH264Packet(idr2, 720, 1280, isConfigFlag = false, isKeyframeFlag = true)

            // Close bridge to flush EOF of session 2
            bridge.disconnectForPassthrough()

            assertTrue("Expected 2 separate TCP sessions on resolution switch", twoSessionsReceived.await(3, TimeUnit.SECONDS))
            assertEquals(2, sessions.size)
            assertArrayEquals(sps1 + pps1 + idr1 + p1, sessions[0])
            assertArrayEquals(sps2 + pps2 + idr2, sessions[1])
        } finally {
            bridge.close()
            server.close()
            acceptThread.interrupt()
        }
    }

    @Test
    fun recamStatusJson_parsesStreamTelemetryAndLensFilter() {
        val json = """
            {
              "root": true,
              "feeder": { "running": true, "pid": 4321 },
              "payload": { "injected": true, "active": true, "hooks_installed": 9 },
              "ring": {
                "present": true,
                "lens_filter": "front",
                "substitute_enabled": true,
                "published": 120,
                "consumed": 118,
                "filtered_out_frames": 45,
                "stream": {
                  "connected": true,
                  "active": true,
                  "codec": "H.264",
                  "width": 1280,
                  "height": 720,
                  "fps": 29.8,
                  "client_ip": "192.168.1.88",
                  "jpeg_warning": false
                }
              }
            }
        """.trimIndent()

        val status = RecamEngineManager.parseStatusJson(json)
        assertTrue(status.rootAvailable)
        assertTrue(status.active)
        assertEquals(9, status.hooksInstalled)
        assertTrue(status.feederRunning)
        assertEquals(LensFilterMode.FRONT_ONLY, status.lensFilter)
        assertTrue(status.substituteEnabled)
        assertTrue(status.streamConnected)
        assertTrue(status.streamActive)
        assertEquals("H.264", status.streamCodec)
        assertEquals(1280, status.streamWidth)
        assertEquals(720, status.streamHeight)
        assertEquals(29.8f, status.streamFps, 0.05f)
        assertEquals("192.168.1.88", status.clientIp)
        assertFalse(status.jpegFallbackWarning)
        assertEquals(45L, status.filteredOutFrames)
    }

    @Test
    fun recamStatusJson_parsesRawNv12AndBitrate() {
        val json = """
            {
              "root": true,
              "feeder": { "running": true, "pid": 5678 },
              "payload": { "injected": true, "active": true, "hooks_installed": 9 },
              "ring": {
                "present": true,
                "lens_filter": "back",
                "substitute_enabled": true,
                "published": 300,
                "consumed": 298,
                "filtered_out_frames": 0,
                "stream": {
                  "connected": true,
                  "active": true,
                  "codec": "RAW NV12",
                  "width": 1280,
                  "height": 720,
                  "fps": 30.0,
                  "bitrate_kbps": 331780,
                  "client_ip": "192.168.1.99",
                  "jpeg_warning": false
                }
              }
            }
        """.trimIndent()

        val status = RecamEngineManager.parseStatusJson(json)
        assertEquals("RAW NV12", status.streamCodec)
        assertEquals(1280, status.streamWidth)
        assertEquals(720, status.streamHeight)
        assertEquals(30.0f, status.streamFps, 0.05f)
        assertEquals(331780, status.streamBitrateKbps)
        assertEquals("331.8 Mbps", StreamStatusSnapshot.formatBitrateKbps(status.streamBitrateKbps))
        assertEquals("850 kbps", StreamStatusSnapshot.formatBitrateKbps(850))
        assertEquals(null, StreamStatusSnapshot.formatBitrateKbps(0))
    }

    @Test
    fun frameStore_tracksRawNv12CodecAndBitrate() {
        var now = 1000L
        val store = FrameStore(clockMs = { now })
        store.onClientConnected("192.168.1.50")
        val yuv = YuvConverter.Yuv420Frame(4, 4, ByteArray(16), ByteArray(4), ByteArray(4))
        // Push 10 frames of 100_000 wire bytes over 1 second (~8 Mbps)
        for (i in 0 until 10) {
            now += 100L
            store.publishYuvFrame(
                width = 4,
                height = 4,
                rotationQuarters = 0,
                mirrorHorizontal = false,
                yuv420 = yuv,
                codec = ScamProtocol.CODEC_RAW_NV12,
                wireBytes = 100_000,
            )
        }
        val snap = store.snapshot(serviceRunning = true, listenPort = 19527)
        assertTrue(snap.streamActive)
        assertEquals("RAW NV12", snap.codecName)
        assertEquals(10.0f, snap.fps, 0.5f)
        assertEquals(8000, snap.bitrateKbps)
        assertEquals("8.0 Mbps", snap.formattedBitrate())
    }

    @Test
    fun recamStatusJson_parsesH265CodecAndCameraState() {
        val json = """
            {
              "root": true,
              "feeder": { "running": true, "pid": 7777 },
              "payload": { "injected": true, "active": true, "hooks_installed": 9 },
              "ring": {
                "present": true,
                "lens_filter": "all",
                "substitute_enabled": true,
                "camera_state": {
                  "state": "BACK_ACTIVE",
                  "code": 1,
                  "active_streams": 2,
                  "target_width": 1920,
                  "target_height": 1080,
                  "last_activity_ms": 123456,
                  "state_seq": 5
                },
                "stream": {
                  "connected": true,
                  "active": true,
                  "codec": "H.265",
                  "width": 1920,
                  "height": 1080,
                  "fps": 30.0,
                  "bitrate_kbps": 18500,
                  "client_ip": "192.168.1.66",
                  "jpeg_warning": false
                },
                "published": 400,
                "consumed": 398,
                "filtered_out_frames": 0
              }
            }
        """.trimIndent()

        val status = RecamEngineManager.parseStatusJson(json)
        assertTrue(status.streamConnected)
        assertTrue(status.streamActive)
        assertEquals("H.265", status.streamCodec)
        assertEquals(1920, status.streamWidth)
        assertEquals(1080, status.streamHeight)
        assertEquals(18500, status.streamBitrateKbps)
        assertEquals("192.168.1.66", status.clientIp)
        assertTrue(status.hapticSyncEnabled)
    }

    @Test
    fun recamStatusJson_parsesHapticSyncFlagAndDefaultConfigEnabled() {
        assertTrue(VirtualCamConfig().hapticSyncEnabled)

        val disabledJson = """
            {
              "root": true,
              "feeder": { "running": true, "pid": 8888 },
              "haptic_sync": { "enabled": false },
              "payload": { "injected": true, "active": true, "hooks_installed": 9 },
              "ring": { "present": true, "lens_filter": "all", "substitute_enabled": true }
            }
        """.trimIndent()
        val disabled = RecamEngineManager.parseStatusJson(disabledJson)
        assertFalse(disabled.hapticSyncEnabled)

        val enabledJson = disabledJson.replace("\"enabled\": false", "\"enabled\": true")
        val enabled = RecamEngineManager.parseStatusJson(enabledJson)
        assertTrue(enabled.hapticSyncEnabled)
    }
}
