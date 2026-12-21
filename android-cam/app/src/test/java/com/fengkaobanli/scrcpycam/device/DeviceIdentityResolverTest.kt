package com.fengkaobanli.scrcpycam.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdentityResolverTest {

    private class MapSettingsReader(
        private val global: Map<String, String?> = emptyMap(),
        private val secure: Map<String, String?> = emptyMap(),
        private val system: Map<String, String?> = emptyMap(),
        private val throwingKeys: Set<String> = emptySet(),
    ) : DeviceSettingsReader {
        override fun getGlobalString(key: String): String? {
            if (key in throwingKeys) throw SecurityException("blocked $key")
            return global[key]
        }

        override fun getSecureString(key: String): String? {
            if (key in throwingKeys) throw SecurityException("blocked $key")
            return secure[key]
        }

        override fun getSystemString(key: String): String? {
            if (key in throwingKeys) throw SecurityException("blocked $key")
            return system[key]
        }
    }

    @Test
    fun normalizeBrand_coversMajorManufacturersAndSubBrands() {
        val cases = listOf(
            Triple("OPPO", "OPPO", "OPPO"),
            Triple("OPPO", "OnePlus", "OnePlus"),
            Triple("OnePlus", "OnePlus", "OnePlus"),
            Triple("Xiaomi", "Xiaomi", "Xiaomi"),
            Triple("Xiaomi", "Redmi", "Redmi"),
            Triple("Xiaomi", "POCO", "POCO"),
            Triple("vivo", "vivo", "vivo"),
            Triple("vivo", "iQOO", "iQOO"),
            Triple("samsung", "samsung", "Samsung"),
            Triple("Google", "google", "Google"),
            Triple("HUAWEI", "HUAWEI", "Huawei"),
            Triple("HUAWEI", "HONOR", "Honor"),
            Triple("OPPO", "realme", "realme"),
            Triple("Nothing", "Nothing", "Nothing"),
            Triple("motorola", "motorola", "Motorola"),
            Triple("Sony", "Sony", "Sony"),
            Triple("Meizu", "Meizu", "Meizu"),
            Triple("LENOVO", "Lenovo", "Lenovo"),
            Triple("asus", "asus", "ASUS"),
        )

        for ((manufacturer, brand, expected) in cases) {
            val resolved = DeviceIdentityResolver.normalizeBrand(manufacturer, brand)
            assertEquals("Failed for $manufacturer/$brand", expected, resolved.canonicalName)
            assertTrue("Expected known brand for $expected", resolved.isKnownBrand)
            assertTrue(resolved.monogram.isNotBlank())
        }
    }

    @Test
    fun normalizeBrand_handlesAliasesUnknownAndBlankValues() {
        val oplus = DeviceIdentityResolver.normalizeBrand("OPLUS", "oplus")
        assertEquals("OPPO", oplus.canonicalName)
        assertEquals("OP", oplus.monogram)

        val custom = DeviceIdentityResolver.normalizeBrand("fairphone mobile", "fairphone")
        assertEquals("Fairphone Mobile", custom.canonicalName)
        assertEquals("FM", custom.monogram)
        assertFalse(custom.isKnownBrand)

        val blank = DeviceIdentityResolver.normalizeBrand("  ", "unknown")
        assertEquals("未知厂商", blank.canonicalName)
        assertEquals("?", blank.monogram)
        assertFalse(blank.isKnownBrand)
    }

    @Test
    fun resolveMarketName_respectsStrictPropertyPriorityAndIgnoresExceptions() {
        val props = mapOf(
            "ro.product.marketname" to "  ",
            "ro.vendor.oplus.market.name" to "OPPO Find X8",
            "ro.product.vendor.marketname" to "Lower Priority Name",
            "ro.oppo.market.name" to "Lowest Priority Name",
        )
        val reader = SystemPropertyReader { key ->
            if (key == "ro.product.marketname") throw IllegalStateException("prop access denied")
            props[key]
        }

        val marketName = DeviceIdentityResolver.resolveMarketName(reader)
        assertEquals("OPPO Find X8", marketName)

        // Verify fallback all the way to the 7th key ro.vivo.market.name
        val vivoReader = SystemPropertyReader { key ->
            when (key) {
                "ro.product.marketname" -> "unknown"
                "ro.vivo.market.name" -> "vivo X200 Pro"
                else -> ""
            }
        }
        assertEquals("vivo X200 Pro", DeviceIdentityResolver.resolveMarketName(vivoReader))

        // Verify null when all keys empty/placeholder
        val emptyReader = SystemPropertyReader { "null" }
        assertNull(DeviceIdentityResolver.resolveMarketName(emptyReader))
    }

    @Test
    fun resolveDeviceName_respectsFallbackChainAndSecurityExceptions() {
        // 1. Settings.Global.DEVICE_NAME takes top priority
        val globalReader = MapSettingsReader(
            global = mapOf("device_name" to "我的主力机"),
            secure = mapOf("bluetooth_name" to "Bluetooth Name"),
        )
        assertEquals(
            "我的主力机",
            DeviceIdentityResolver.resolveDeviceName(globalReader, "OPPO Find X8", "PKX110"),
        )

        // 2. Falls back to Secure bluetooth_name if Global throws or is empty
        val btFallbackReader = MapSettingsReader(
            global = mapOf("device_name" to ""),
            secure = mapOf("bluetooth_name" to "Find X8 Pro"),
        )
        assertEquals(
            "Find X8 Pro",
            DeviceIdentityResolver.resolveDeviceName(btFallbackReader, "OPPO Find X8", "PKX110"),
        )

        // 3. Falls back to market_name setting if bluetooth_name throws SecurityException
        val marketSettingReader = MapSettingsReader(
            global = mapOf("market_name" to "OnePlus 13"),
            throwingKeys = setOf("bluetooth_name"),
        )
        assertEquals(
            "OnePlus 13",
            DeviceIdentityResolver.resolveDeviceName(marketSettingReader, "Fallback Market", "PJZ110"),
        )

        // 4. Falls back to resolved marketName, then Build.MODEL, then neutral label
        val emptyReader = MapSettingsReader()
        assertEquals(
            "OPPO Find X8",
            DeviceIdentityResolver.resolveDeviceName(emptyReader, "OPPO Find X8", "PKX110"),
        )
        assertEquals(
            "PKX110",
            DeviceIdentityResolver.resolveDeviceName(emptyReader, null, "PKX110"),
        )
        assertEquals(
            "Android 设备",
            DeviceIdentityResolver.resolveDeviceName(emptyReader, "unknown", " "),
        )
    }

    @Test
    fun resolve_combinesMarketNameAndDistinctModelCodeCleanly() {
        val info = DeviceIdentityResolver.resolve(
            build = BuildFields(
                manufacturer = "OPPO",
                brand = "OPPO",
                model = "PKX110",
                versionRelease = "15",
                sdkInt = 35,
                primaryAbi = "arm64-v8a",
            ),
            propertyReader = SystemPropertyReader { key ->
                if (key == "ro.vendor.oplus.market.name") "OPPO Find X8" else ""
            },
            settingsReader = MapSettingsReader(
                global = mapOf("device_name" to "工作室测试机"),
            ),
        )

        assertEquals("工作室测试机", info.deviceName)
        assertEquals("OPPO", info.brand.canonicalName)
        assertEquals("OP", info.brand.monogram)
        assertEquals("OPPO Find X8", info.displayModel)
        assertEquals("PKX110", info.modelCode)
        assertTrue(info.hasDistinctModelCode)
        assertEquals("PKX110", info.distinctModelCodeOrNull)
        assertEquals("OPPO Find X8 (PKX110)", info.formattedModelWithCode)
        assertEquals("Android 15 (API 35)", info.androidVersionLabel)
        assertEquals("arm64-v8a", info.primaryAbi)
    }

    @Test
    fun resolve_avoidsDuplicatingModelCodeWhenMarketNameMatchesModel() {
        val info = DeviceIdentityResolver.resolve(
            build = BuildFields(
                manufacturer = "Google",
                brand = "google",
                model = "Pixel 9 Pro",
                versionRelease = "15",
                sdkInt = 35,
                primaryAbi = "arm64-v8a",
            ),
            propertyReader = SystemPropertyReader { key ->
                if (key == "ro.product.marketname") "pixel 9 pro" else null
            },
            settingsReader = MapSettingsReader(),
        )

        assertEquals("Google", info.brand.canonicalName)
        assertFalse(info.hasDistinctModelCode)
        assertNull(info.distinctModelCodeOrNull)
        assertEquals("pixel 9 pro", info.formattedModelWithCode)
    }
}
