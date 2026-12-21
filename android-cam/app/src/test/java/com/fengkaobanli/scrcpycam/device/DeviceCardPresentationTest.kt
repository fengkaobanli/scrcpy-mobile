package com.fengkaobanli.scrcpycam.device

import com.fengkaobanli.scrcpycam.stream.LocalEndpointInfo
import com.fengkaobanli.scrcpycam.stream.RecamRuntimeStatus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.fengkaobanli.scrcpycam.stream.VirtualCamConfig
import com.fengkaobanli.scrcpycam.stream.VirtualCamEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCardPresentationTest {

    @Test
    fun buildConnectedPeers_returnsEmptyWhenStoppedOrDisconnected() {
        val stopped = StreamStatusSnapshot(serviceRunning = false, clientConnected = true)
        assertTrue(DeviceCardPresentation.buildConnectedPeers(stopped).isEmpty())

        val listeningIdle = StreamStatusSnapshot(serviceRunning = true, clientConnected = false)
        assertTrue(DeviceCardPresentation.buildConnectedPeers(listeningIdle).isEmpty())
    }

    @Test
    fun buildConnectedPeers_exposesRealMetricsAndHidesUnknownVendorModel() {
        val streaming = StreamStatusSnapshot(
            serviceRunning = true,
            listenPort = 19527,
            clientConnected = true,
            clientAddress = "10.144.0.12",
            streamActive = true,
            codecName = "H.265",
            width = 1920,
            height = 1080,
            fps = 30.0f,
            bitrateKbps = 6500,
            config = VirtualCamConfig(
                enabled = true,
                engine = VirtualCamEngine.SYSTEM_RECAM,
                hapticSyncEnabled = true,
            ),
        )

        val peers = DeviceCardPresentation.buildConnectedPeers(streaming)
        assertEquals(1, peers.size)
        val peer = peers.first()
        assertEquals("10.144.0.12", peer.addressLabel)
        assertEquals("推流中", peer.statusBadge)
        assertEquals(StatusTone.ACTIVE, peer.statusTone)
        assertEquals("H.265 全 I 帧 · 1920×1080 · 30.0 FPS · 6.5 Mbps", peer.streamSummary)
        assertEquals("震动同步就绪", peer.hapticBadge)
        assertNull(peer.manufacturer)
        assertNull(peer.model)
    }

    @Test
    fun buildConnectedPeers_handlesBypassedConnectionGracefully() {
        val bypassed = StreamStatusSnapshot(
            serviceRunning = true,
            listenPort = 19527,
            clientConnected = true,
            clientAddress = "192.168.1.20",
            streamActive = false,
            config = VirtualCamConfig(
                enabled = false,
                engine = VirtualCamEngine.LSPOSED,
            ),
        )

        val peer = DeviceCardPresentation.buildConnectedPeers(bypassed).single()
        assertEquals("已连接 · 直通物理相机", peer.statusBadge)
        assertEquals(StatusTone.WAITING, peer.statusTone)
        assertNull(peer.streamSummary)
        assertNull(peer.hapticBadge)
    }

    @Test
    fun buildLocalDeviceMetaTags_omitsDuplicateModelCode() {
        val info = DeviceInfo(
            deviceName = "Find X8",
            brand = DeviceBrandInfo("OPPO", "OP", "oppo", true),
            marketName = "OPPO Find X8",
            modelCode = "PKX110",
            rawManufacturer = "OPPO",
            rawBrand = "OPPO",
            androidVersionLabel = "Android 15 (API 35)",
            sdkInt = 35,
            primaryAbi = "arm64-v8a",
        )
        assertEquals(
            listOf("厂商 OPPO", "型号 PKX110", "arm64-v8a", "API 35"),
            DeviceCardPresentation.buildLocalDeviceMetaTags(info),
        )

        val diag = DeviceCardPresentation.buildDiagnosticsSummary(
            deviceInfo = info,
            snapshot = StreamStatusSnapshot(serviceRunning = true),
            probedRecam = RecamRuntimeStatus(rootAvailable = true, active = true, hooksInstalled = 4, feederRunning = true),
            endpoints = listOf(LocalEndpointInfo("wlan0", "192.168.1.88", "Wi-Fi", 2)),
            notificationsGranted = true,
            ignoringBatteryOptimizations = false,
        )
        assertTrue(diag.contains("OPPO Find X8 (PKX110)"))
        assertTrue(diag.contains("192.168.1.88:19527"))
    }
}
