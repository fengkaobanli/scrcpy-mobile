package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class LoopbackRelayTest {

    @Test
    fun relayServerAndClient_roundTripStatusAndFrames() {
        val fakeClock = AtomicLong(1_000L)
        val store = FrameStore(clockMs = { fakeClock.get() })
        val server = LoopbackRelayServer(store, port = 0)
        server.start()

        try {
            val port = server.boundPort
            assertTrue("Expected ephemeral port > 0, got $port", port > 0)
            val client = LoopbackRelayClient(port = port)

            // 1. Initially INACTIVE
            val initialStatus = client.queryStatus(timeoutMs = 500)
            assertNotNull(initialStatus)
            assertFalse(initialStatus!!.active)

            // 2. Connect sender & publish JPEG frame -> ACTIVE
            store.onClientConnected("10.144.0.2")
            store.updateConfig(
                VirtualCamConfig(
                    enabled = true,
                    rotationOverrideDegrees = 90,
                    mirrorHorizontal = true,
                )
            )
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
            store.publishJpegFrame(
                width = 1280,
                height = 720,
                rotationQuarters = 0,
                mirrorHorizontal = false,
                jpegBytes = fakeJpeg,
            )

            val activeStatus = client.queryStatus(timeoutMs = 500)
            assertNotNull(activeStatus)
            assertTrue(activeStatus!!.active)
            assertEquals(1, activeStatus.rotationOverrideQuarters) // 90°
            assertTrue(activeStatus.mirrorOverride)

            // 3. Subscribe and verify live JPEG frame, subsequent YUV420 frame, and INACTIVE transition
            val received = CopyOnWriteArrayList<LoopbackRelayProtocol.RelayFrameMessage>()
            val gotFirstJpeg = CountDownLatch(1)
            val gotYuv = CountDownLatch(1)
            val gotInactive = CountDownLatch(1)
            val keepRunning = AtomicBoolean(true)

            val subThread = Thread {
                try {
                    client.subscribe(
                        connectTimeoutMs = 500,
                        readTimeoutMs = 500,
                        shouldContinue = { keepRunning.get() },
                        onMessage = { msg ->
                            received.add(msg)
                            when (msg.msgType) {
                                LoopbackRelayProtocol.MSG_FRAME_JPEG -> gotFirstJpeg.countDown()
                                LoopbackRelayProtocol.MSG_FRAME_YUV420_PLANAR -> gotYuv.countDown()
                                LoopbackRelayProtocol.MSG_INACTIVE -> gotInactive.countDown()
                            }
                        },
                    )
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            assertTrue("Timed out waiting for JPEG frame", gotFirstJpeg.await(3, TimeUnit.SECONDS))
            val jpegMsg = received.first { it.msgType == LoopbackRelayProtocol.MSG_FRAME_JPEG }
            assertEquals(1280, jpegMsg.width)
            assertEquals(720, jpegMsg.height)
            assertEquals(1, jpegMsg.rotationQuarters) // overridden to 90°
            assertTrue(jpegMsg.mirrorHorizontal)
            assertArrayEquals(fakeJpeg, jpegMsg.payload)

            // Publish an H.264-decoded YUV420 frame
            val yuv = YuvConverter.Yuv420Frame(
                width = 4,
                height = 2,
                y = ByteArray(8) { (100 + it).toByte() },
                u = ByteArray(2) { 120.toByte() },
                v = ByteArray(2) { 140.toByte() },
            )
            store.publishYuvFrame(4, 2, rotationQuarters = 2, mirrorHorizontal = false, yuv420 = yuv)
            assertTrue("Timed out waiting for YUV frame", gotYuv.await(3, TimeUnit.SECONDS))
            val yuvMsg = received.first { it.msgType == LoopbackRelayProtocol.MSG_FRAME_YUV420_PLANAR }
            assertEquals(4, yuvMsg.width)
            assertEquals(2, yuvMsg.height)
            assertArrayEquals(yuv.toPackedI420(), yuvMsg.payload)

            // Advance clock past 3000ms idle timeout -> stream becomes INACTIVE immediately
            fakeClock.addAndGet(ScamProtocol.IDLE_TIMEOUT_MS + 100L)
            store.notifyListeners()
            assertTrue("Timed out waiting for INACTIVE notification", gotInactive.await(3, TimeUnit.SECONDS))

            val afterTimeoutStatus = client.queryStatus(timeoutMs = 500)
            assertNotNull(afterTimeoutStatus)
            assertFalse(afterTimeoutStatus!!.active)

            keepRunning.set(false)
            subThread.interrupt()
            subThread.join(1000)
        } finally {
            server.stop()
        }
    }
}
