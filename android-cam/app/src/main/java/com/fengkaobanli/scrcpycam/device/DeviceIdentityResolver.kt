package com.fengkaobanli.scrcpycam.device

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.Locale

/**
 * Normalized manufacturer/brand identity used for consistent display & brand badge rendering.
 */
data class DeviceBrandInfo(
    val canonicalName: String,
    val monogram: String,
    val brandKey: String,
    val isKnownBrand: Boolean,
)

/**
 * Structured device identity resolved from real Android system fields and read-only properties.
 */
data class DeviceInfo(
    val deviceName: String,
    val brand: DeviceBrandInfo,
    val marketName: String?,
    val modelCode: String,
    val rawManufacturer: String,
    val rawBrand: String,
    val androidVersionLabel: String,
    val sdkInt: Int,
    val primaryAbi: String?,
) {
    /** Primary model string shown in UI: prefers market name, falls back to Build.MODEL. */
    val displayModel: String
        get() = marketName?.takeIf { it.isNotBlank() } ?: modelCode

    /** True when both market name and internal model code exist and carry distinct information. */
    val hasDistinctModelCode: Boolean
        get() {
            val market = marketName?.trim().orEmpty()
            val code = modelCode.trim()
            if (market.isEmpty() || code.isEmpty()) return false
            return !market.equals(code, ignoreCase = true)
        }

    /** Secondary model caption, e.g. "PKX110" when market name is already shown, null otherwise. */
    val distinctModelCodeOrNull: String?
        get() = if (hasDistinctModelCode) modelCode else null

    /** Concise single-line model summary: e.g. "OPPO Find X8 (PKX110)" or "PKX110". */
    val formattedModelWithCode: String
        get() = if (hasDistinctModelCode) "$displayModel ($modelCode)" else displayModel
}

/**
 * Read-only system property probe abstraction for safe testing and runtime fault isolation.
 */
fun interface SystemPropertyReader {
    fun get(key: String): String?
}

/**
 * Read-only Android Settings probe abstraction (no runtime permissions required).
 */
interface DeviceSettingsReader {
    fun getGlobalString(key: String): String?
    fun getSecureString(key: String): String?
    fun getSystemString(key: String): String?
}

/**
 * Snapshot of static Build values so [DeviceIdentityResolver] stays 100% unit-testable on JVM.
 */
data class BuildFields(
    val manufacturer: String?,
    val brand: String?,
    val model: String?,
    val versionRelease: String?,
    val sdkInt: Int,
    val primaryAbi: String?,
) {
    companion object {
        fun fromSystem(): BuildFields = BuildFields(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
            versionRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            primaryAbi = Build.SUPPORTED_ABIS?.firstOrNull(),
        )
    }
}

/**
 * Resolves real device brand/manufacturer, market model name + internal model code,
 * and user-facing device name without requesting dangerous runtime permissions.
 */
object DeviceIdentityResolver {

    val MARKET_NAME_PROPERTY_KEYS: List<String> = listOf(
        "ro.product.marketname",
        "ro.vendor.oplus.market.name",
        "ro.product.vendor.marketname",
        "ro.config.marketing_name",
        "ro.product.odm.marketname",
        "ro.oppo.market.name",
        "ro.vivo.market.name",
    )

    private val PLACEHOLDER_VALUES: Set<String> = setOf(
        "unknown",
        "<unknown>",
        "null",
        "none",
        "n/a",
        "na",
        "undefined",
        "generic",
    )

    private data class BrandRule(
        val canonicalName: String,
        val monogram: String,
        val brandKey: String,
        val aliases: Set<String>,
    )

    private val BRAND_RULES: List<BrandRule> = listOf(
        BrandRule("OPPO", "OP", "oppo", setOf("oppo", "oplus", "heytap")),
        BrandRule("OnePlus", "1+", "oneplus", setOf("oneplus", "one plus")),
        BrandRule("Xiaomi", "MI", "xiaomi", setOf("xiaomi", "mi")),
        BrandRule("Redmi", "RM", "redmi", setOf("redmi")),
        BrandRule("POCO", "PO", "poco", setOf("poco")),
        BrandRule("vivo", "VV", "vivo", setOf("vivo")),
        BrandRule("iQOO", "iQ", "iqoo", setOf("iqoo")),
        BrandRule("Samsung", "SS", "samsung", setOf("samsung")),
        BrandRule("Google", "G", "google", setOf("google")),
        BrandRule("Huawei", "HW", "huawei", setOf("huawei")),
        BrandRule("Honor", "HN", "honor", setOf("honor")),
        BrandRule("realme", "RL", "realme", setOf("realme")),
        BrandRule("Nothing", "NT", "nothing", setOf("nothing")),
        BrandRule("Motorola", "M", "motorola", setOf("motorola", "moto")),
        BrandRule("Sony", "SN", "sony", setOf("sony", "sony ericsson")),
        BrandRule("Meizu", "MZ", "meizu", setOf("meizu")),
        BrandRule("Lenovo", "LN", "lenovo", setOf("lenovo")),
        BrandRule("ASUS", "AS", "asus", setOf("asus", "rog")),
        BrandRule("Apple", "AP", "apple", setOf("apple")),
        BrandRule("ZTE", "ZT", "zte", setOf("zte")),
        BrandRule("nubia", "NB", "nubia", setOf("nubia")),
        BrandRule("RedMagic", "RG", "redmagic", setOf("redmagic", "red magic")),
        BrandRule("Nokia", "NK", "nokia", setOf("nokia", "hmd global")),
        BrandRule("Sharp", "SH", "sharp", setOf("sharp")),
        BrandRule("LG", "LG", "lg", setOf("lg", "lge")),
    )

    private val ALIAS_LOOKUP: Map<String, BrandRule> = buildMap {
        for (rule in BRAND_RULES) {
            for (alias in rule.aliases) {
                put(alias.lowercase(Locale.ROOT), rule)
            }
        }
    }

    fun resolve(context: Context): DeviceInfo {
        val resolver = runCatching { context.contentResolver }.getOrNull()
        return resolve(
            build = BuildFields.fromSystem(),
            propertyReader = DefaultSystemPropertyReader,
            settingsReader = ContentResolverSettingsReader(resolver),
        )
    }

    fun resolve(
        build: BuildFields,
        propertyReader: SystemPropertyReader,
        settingsReader: DeviceSettingsReader,
    ): DeviceInfo {
        val rawManufacturer = sanitizeRaw(build.manufacturer)
        val rawBrand = sanitizeRaw(build.brand)
        val modelCode = sanitizeValue(build.model) ?: ""

        val brandInfo = normalizeBrand(rawManufacturer, rawBrand)
        val marketName = resolveMarketName(propertyReader)
        val deviceName = resolveDeviceName(
            settingsReader = settingsReader,
            marketName = marketName,
            modelCode = modelCode,
        )

        val release = sanitizeValue(build.versionRelease)
        val androidVersionLabel = if (release != null && build.sdkInt > 0) {
            "Android $release (API ${build.sdkInt})"
        } else if (release != null) {
            "Android $release"
        } else if (build.sdkInt > 0) {
            "Android API ${build.sdkInt}"
        } else {
            "Android"
        }

        return DeviceInfo(
            deviceName = deviceName,
            brand = brandInfo,
            marketName = marketName,
            modelCode = modelCode,
            rawManufacturer = rawManufacturer,
            rawBrand = rawBrand,
            androidVersionLabel = androidVersionLabel,
            sdkInt = build.sdkInt,
            primaryAbi = sanitizeValue(build.primaryAbi),
        )
    }

    /**
     * Normalizes manufacturer/brand into a canonical vendor display name and badge.
     * Checks [brand] before [manufacturer] so sub-brands (OnePlus, Redmi, POCO, iQOO, realme, Honor)
     * are recognized accurately even when `Build.MANUFACTURER` reports the parent company.
     */
    fun normalizeBrand(manufacturer: String?, brand: String?): DeviceBrandInfo {
        val cleanBrand = sanitizeValue(brand)
        val cleanManufacturer = sanitizeValue(manufacturer)

        matchBrandRule(cleanBrand)?.let { return it.toBrandInfo() }
        matchBrandRule(cleanManufacturer)?.let { return it.toBrandInfo() }

        val fallbackRaw = cleanManufacturer ?: cleanBrand
        if (fallbackRaw == null) {
            return DeviceBrandInfo(
                canonicalName = "未知厂商",
                monogram = "?",
                brandKey = "generic",
                isKnownBrand = false,
            )
        }

        val prettyName = formatFallbackBrandName(fallbackRaw)
        return DeviceBrandInfo(
            canonicalName = prettyName,
            monogram = buildMonogram(prettyName),
            brandKey = "generic",
            isKnownBrand = false,
        )
    }

    /**
     * Probes read-only market-name system properties in strict priority order.
     */
    fun resolveMarketName(propertyReader: SystemPropertyReader): String? {
        for (key in MARKET_NAME_PROPERTY_KEYS) {
            val value = runCatching { propertyReader.get(key) }.getOrNull()
            val clean = sanitizeValue(value)
            if (clean != null) {
                return clean
            }
        }
        return null
    }

    /**
     * Resolves user-facing device name using safe read-only Settings lookups, then falls back
     * gracefully to [marketName], [modelCode], and finally a neutral label.
     */
    fun resolveDeviceName(
        settingsReader: DeviceSettingsReader,
        marketName: String?,
        modelCode: String?,
    ): String {
        val candidates = listOf(
            { settingsReader.getGlobalString(Settings.Global.DEVICE_NAME) },
            { settingsReader.getSecureString("bluetooth_name") },
            { settingsReader.getGlobalString("market_name") },
            { settingsReader.getSystemString("market_name") },
            { settingsReader.getSystemString("device_name") },
        )
        for (probe in candidates) {
            val value = runCatching { probe() }.getOrNull()
            val clean = sanitizeValue(value)
            if (clean != null) {
                return clean
            }
        }
        return sanitizeValue(marketName)
            ?: sanitizeValue(modelCode)
            ?: "Android 设备"
    }

    private fun matchBrandRule(value: String?): BrandRule? {
        if (value == null) return null
        val key = value.trim().lowercase(Locale.ROOT)
        ALIAS_LOOKUP[key]?.let { return it }
        val compact = key.replace(Regex("[^a-z0-9]+"), " ").trim()
        ALIAS_LOOKUP[compact]?.let { return it }
        // Match first token when vendor appends suffix like "Samsung Electronics" or "OnePlus Technology"
        val firstToken = compact.substringBefore(' ')
        if (firstToken.isNotEmpty() && firstToken != compact) {
            ALIAS_LOOKUP[firstToken]?.let { return it }
        }
        return null
    }

    private fun BrandRule.toBrandInfo(): DeviceBrandInfo = DeviceBrandInfo(
        canonicalName = canonicalName,
        monogram = monogram,
        brandKey = brandKey,
        isKnownBrand = true,
    )

    private fun formatFallbackBrandName(raw: String): String {
        val collapsed = raw.trim().replace(Regex("\\s+"), " ")
        return collapsed.split(' ').joinToString(" ") { token ->
            if (token.isEmpty()) {
                token
            } else if (token.length <= 3 && token.all { it.isLetterOrDigit() } && token.any { it.isUpperCase() }) {
                token.uppercase(Locale.ROOT)
            } else {
                val lower = token.lowercase(Locale.ROOT)
                lower.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }
        }
    }

    private fun buildMonogram(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "?"
        if (parts.size >= 2) {
            val a = parts[0].firstOrNull { it.isLetterOrDigit() }
            val b = parts[1].firstOrNull { it.isLetterOrDigit() }
            if (a != null && b != null) {
                return "${a.uppercaseChar()}${b.uppercaseChar()}"
            }
        }
        val chars = parts[0].filter { it.isLetterOrDigit() }
        return when {
            chars.length >= 2 -> chars.substring(0, 2).uppercase(Locale.ROOT)
            chars.length == 1 -> chars.uppercase(Locale.ROOT)
            else -> parts[0].take(1).uppercase(Locale.ROOT)
        }
    }

    private fun sanitizeRaw(value: String?): String = value?.trim().orEmpty()

    internal fun sanitizeValue(value: String?): String? {
        val trimmed = value?.trim()?.replace(Regex("\\s+"), " ") ?: return null
        if (trimmed.isEmpty()) return null
        if (trimmed.lowercase(Locale.ROOT) in PLACEHOLDER_VALUES) return null
        return trimmed
    }

    private object DefaultSystemPropertyReader : SystemPropertyReader {
        private val getMethod by lazy {
            runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                clazz.getMethod("get", String::class.java, String::class.java)
            }.getOrNull()
        }

        override fun get(key: String): String? {
            return runCatching {
                val method = getMethod ?: return null
                method.invoke(null, key, "") as? String
            }.getOrNull()
        }
    }

    private class ContentResolverSettingsReader(
        private val contentResolver: ContentResolver?,
    ) : DeviceSettingsReader {
        override fun getGlobalString(key: String): String? {
            val cr = contentResolver ?: return null
            return runCatching { Settings.Global.getString(cr, key) }.getOrNull()
        }

        override fun getSecureString(key: String): String? {
            val cr = contentResolver ?: return null
            return runCatching { Settings.Secure.getString(cr, key) }.getOrNull()
        }

        override fun getSystemString(key: String): String? {
            val cr = contentResolver ?: return null
            return runCatching { Settings.System.getString(cr, key) }.getOrNull()
        }
    }
}
