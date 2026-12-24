package com.fengkaobanli.scrcpycam.companion

import android.media.AudioManager
import com.fengkaobanli.scrcpycam.device.DeviceBrandInfo
import com.fengkaobanli.scrcpycam.device.DeviceCardPresentation
import com.fengkaobanli.scrcpycam.device.DeviceInfo
import com.fengkaobanli.scrcpycam.stream.LocalEndpointInfo
import com.fengkaobanli.scrcpycam.stream.RecamRuntimeStatus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.scrcpy.remote.companion.CompanionAppScanner
import com.scrcpy.remote.companion.CompanionNotificationListener
import com.scrcpy.remote.companion.CompanionService
import com.scrcpy.remote.companion.CompanionTelemetryCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionUnifiedContractTest {

    @Test
    fun unifiedComponentConstants_matchManifestAndProtocolContract() {
        assertEquals("com.fengkaobanli.scrcpycam", CompanionBridge.PACKAGE_NAME)
        assertEquals("scrcpy_companion", CompanionBridge.SOCKET_NAME)
        assertEquals("localabstract:scrcpy_companion", CompanionBridge.ABSTRACT_SOCKET_ADDRESS)
        assertEquals(3, CompanionBridge.PROTOCOL_VERSION)

        assertEquals(
            "com.fengkaobanli.scrcpycam/com.scrcpy.remote.companion.CompanionService",
            CompanionBridge.SERVICE_COMPONENT,
        )
        assertEquals(
            "com.fengkaobanli.scrcpycam/com.scrcpy.remote.companion.CompanionNotificationListener",
            CompanionBridge.NOTIFICATION_LISTENER_COMPONENT,
        )
        assertEquals(
            "com.fengkaobanli.scrcpycam/com.scrcpy.remote.companion.CompanionLaunchActivity",
            CompanionBridge.LAUNCH_ACTIVITY_COMPONENT,
        )
    }

    @Test
    fun companionNotificationChannelAndId_doNotCollideWithRemoteCam() {
        assertNotEquals("scrcpy_cam_receiver_channel", CompanionService.CHANNEL_ID)
        assertNotEquals(19527, CompanionService.NOTIFICATION_ID)
        assertEquals("scrcpy_companion_channel", CompanionService.CHANNEL_ID)
        assertEquals(41021, CompanionService.NOTIFICATION_ID)
    }

    @Test
    fun buildPongLine_matchesProtocolV3WireFormat() {
        assertEquals("PONG\t3\tOPPO\t35\n", CompanionService.buildPongLine("OPPO", 35))
        assertEquals(
            "PONG\t3\tOne Plus\t34\n",
            CompanionService.buildPongLine("One\tPlus\r\n", 34),
        )
        assertEquals("PONG\t3\t\t33\n", CompanionService.buildPongLine(null, 33))
    }

    @Test
    fun commandOptionAndPayloadParsing_handlesAllWireCases() {
        val tokens = "ICONS mode=custom:com.demo.pack size=144 system=1 extra_clones=com.tencent.mm,bad pkg,com.eg.android.AlipayGphone"
            .split(Regex("\\s+"))
            .toTypedArray()
        val opts = CompanionService.parseOpts(tokens, 1)
        assertEquals("custom:com.demo.pack", opts["mode"])
        assertEquals("144", opts["size"])
        assertEquals("1", opts["system"])

        val clones = CompanionService.parseExtraClones("com.tencent.mm, invalid pkg, x, com.eg.android.AlipayGphone")
        assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), clones)

        assertEquals(112, CompanionService.parseIconSize(emptyMap()))
        assertEquals(48, CompanionService.parseIconSize(mapOf("size" to "12")))
        assertEquals(192, CompanionService.parseIconSize(mapOf("size" to "512")))
        assertEquals(112, CompanionService.parseIconSize(mapOf("size" to "not-a-number")))

        val cmdPayload = CompanionService.extractCmdJsonPayload(
            """CMD {"action":"set_volume","stream":"music","value":8}""",
        )
        assertEquals("""{"action":"set_volume","stream":"music","value":8}""", cmdPayload)
        assertEquals("", CompanionService.extractCmdJsonPayload("CMD"))
    }

    @Test
    fun notificationListenerFlatListCheck_matchesUnifiedComponentWithoutLegacyFalsePositive() {
        val unifiedEntry = "com.fengkaobanli.scrcpycam/com.scrcpy.remote.companion.CompanionNotificationListener"
        val legacyEntry = "com.scrcpy.remote.companion/.CompanionNotificationListener"
        val otherEntry = "com.android.systemui/.NotificationListener"

        assertTrue(
            CompanionNotificationListener.isNotificationAccessEnabledInFlatList(
                "$otherEntry:$unifiedEntry",
                CompanionBridge.PACKAGE_NAME,
                CompanionBridge.NOTIFICATION_LISTENER_CLASS_NAME,
            ),
        )
        assertFalse(
            CompanionNotificationListener.isNotificationAccessEnabledInFlatList(
                "$otherEntry:$legacyEntry",
                CompanionBridge.PACKAGE_NAME,
                CompanionBridge.NOTIFICATION_LISTENER_CLASS_NAME,
            ),
        )
        assertFalse(
            CompanionNotificationListener.isNotificationAccessEnabledInFlatList(
                "",
                CompanionBridge.PACKAGE_NAME,
                CompanionBridge.NOTIFICATION_LISTENER_CLASS_NAME,
            ),
        )
    }

    @Test
    fun scannerAndTelemetryHelpers_validatePackagesSsidAndVolumeStreams() {
        assertTrue(CompanionAppScanner.isValidPkg("com.tencent.mm"))
        assertTrue(CompanionAppScanner.isValidPkg("com.fengkaobanli.scrcpycam"))
        assertFalse(CompanionAppScanner.isValidPkg("no_dot"))
        assertFalse(CompanionAppScanner.isValidPkg("com.has space"))
        assertFalse(CompanionAppScanner.isValidPkg("com.bad-char"))
        assertEquals("Hello World", CompanionAppScanner.sanitizeSingleLine("Hello\tWorld\n"))

        assertEquals(AudioManager.STREAM_MUSIC, CompanionTelemetryCollector.resolveStreamType("music"))
        assertEquals(AudioManager.STREAM_RING, CompanionTelemetryCollector.resolveStreamType(" RING "))
        assertEquals(AudioManager.STREAM_NOTIFICATION, CompanionTelemetryCollector.resolveStreamType("notification"))
        assertEquals(AudioManager.STREAM_ALARM, CompanionTelemetryCollector.resolveStreamType("alarm"))
        assertEquals(Int.MIN_VALUE, CompanionTelemetryCollector.resolveStreamType("unknown"))

        assertEquals(0, CompanionTelemetryCollector.clampVolume(-3, 0, 15))
        assertEquals(15, CompanionTelemetryCollector.clampVolume(99, 0, 15))
        assertEquals(7, CompanionTelemetryCollector.clampVolume(7, 0, 15))

        assertEquals("HomeWiFi_5G", CompanionTelemetryCollector.sanitizeWifiSsid("\"HomeWiFi_5G\""))
        assertEquals("", CompanionTelemetryCollector.sanitizeWifiSsid("<unknown ssid>"))
        assertEquals("", CompanionTelemetryCollector.sanitizeWifiSsid("0x"))
        assertEquals("", CompanionTelemetryCollector.sanitizeWifiSsid(null))
    }

    @Test
    fun diagnosticsSummary_includesCompanionAndNotificationListenerStatus() {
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
        val diag = DeviceCardPresentation.buildDiagnosticsSummary(
            deviceInfo = info,
            snapshot = StreamStatusSnapshot(serviceRunning = true),
            probedRecam = RecamRuntimeStatus(rootAvailable = true, active = true, hooksInstalled = 4, feederRunning = true),
            endpoints = listOf(LocalEndpointInfo("wlan0", "192.168.1.88", "Wi-Fi", 2)),
            notificationsGranted = true,
            ignoringBatteryOptimizations = true,
            companionRunning = true,
            notificationListenerGranted = true,
        )
        assertTrue(diag.contains("伴生服务：运行中 · localabstract:scrcpy_companion · 协议 v3"))
        assertTrue(diag.contains("通知使用权已授权"))
    }
}
