package com.fengkaobanli.scrcpycam.device

import com.fengkaobanli.scrcpycam.stream.LensFilterMode
import com.fengkaobanli.scrcpycam.stream.LocalEndpointInfo
import com.fengkaobanli.scrcpycam.stream.RecamRuntimeStatus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.fengkaobanli.scrcpycam.stream.VirtualCamEngine
import java.util.Locale

enum class StatusTone {
    ACTIVE,
    WAITING,
    INACTIVE,
    NEUTRAL,
}

/**
 * Structured representation of a connected remote peer node for the home device list card.
 * Unknown fields (such as peer vendor/model when not sent over SCAM) are left null so the UI
 * hides them cleanly instead of fabricating values.
 */
data class ConnectedPeerCardModel(
    val title: String,
    val addressLabel: String,
    val sessionRoleLabel: String,
    val statusBadge: String,
    val statusTone: StatusTone,
    val streamSummary: String?,
    val hapticBadge: String?,
    val manufacturer: String? = null,
    val model: String? = null,
)

/**
 * Pure presentation helpers mapping live [StreamStatusSnapshot] + [DeviceInfo] into structured
 * M3 card models and diagnostic summaries.
 */
object DeviceCardPresentation {

    fun buildConnectedPeers(snapshot: StreamStatusSnapshot): List<ConnectedPeerCardModel> {
        if (!snapshot.serviceRunning || !snapshot.clientConnected) {
            return emptyList()
        }

        val rawIp = snapshot.clientAddress?.trim()?.takeIf { it.isNotEmpty() }
        val addressLabel = rawIp ?: "未知对端地址"
        val title = "远程推流端"
        val role = "SCAM 推流会话 · TCP ${snapshot.listenPort}"

        val (badge, tone) = when {
            snapshot.streamActive -> "推流中" to StatusTone.ACTIVE
            !snapshot.config.enabled -> "已连接 · 直通物理相机" to StatusTone.WAITING
            else -> "已连接 · 待机" to StatusTone.WAITING
        }

        val streamSummary = if (snapshot.streamActive && snapshot.width > 0 && snapshot.height > 0) {
            val codec = formatCodecLabel(snapshot.codecName)
            val bitrate = snapshot.formattedBitrate()
            val fpsText = String.format(Locale.US, "%.1f FPS", snapshot.fps)
            if (bitrate != null) {
                "$codec · ${snapshot.width}×${snapshot.height} · $fpsText · $bitrate"
            } else {
                "$codec · ${snapshot.width}×${snapshot.height} · $fpsText"
            }
        } else {
            null
        }

        val hapticBadge = if (snapshot.config.engine == VirtualCamEngine.SYSTEM_RECAM) {
            if (snapshot.config.hapticSyncEnabled) "震动同步就绪" else "震动同步已关闭"
        } else {
            null
        }

        return listOf(
            ConnectedPeerCardModel(
                title = title,
                addressLabel = addressLabel,
                sessionRoleLabel = role,
                statusBadge = badge,
                statusTone = tone,
                streamSummary = streamSummary,
                hapticBadge = hapticBadge,
                manufacturer = null,
                model = null,
            )
        )
    }

    fun buildLocalDeviceMetaTags(info: DeviceInfo): List<String> {
        val tags = ArrayList<String>(4)
        tags.add("厂商 ${info.brand.canonicalName}")
        info.distinctModelCodeOrNull?.let { code ->
            tags.add("型号 $code")
        }
        info.primaryAbi?.let { abi ->
            tags.add(abi)
        }
        if (info.sdkInt > 0) {
            tags.add("API ${info.sdkInt}")
        }
        return tags
    }

    fun formatCodecLabel(rawCodecName: String): String = when (rawCodecName) {
        "CONNECTED" -> "已连接"
        "NONE" -> "无"
        "H.265" -> "H.265 全 I 帧"
        else -> rawCodecName
    }

    fun formatLensLabel(mode: LensFilterMode): String = when (mode) {
        LensFilterMode.ALL -> "全部镜头"
        LensFilterMode.FRONT_ONLY -> "仅前置"
        LensFilterMode.BACK_ONLY -> "仅后置"
    }

    fun buildDiagnosticsSummary(
        deviceInfo: DeviceInfo,
        snapshot: StreamStatusSnapshot,
        probedRecam: RecamRuntimeStatus,
        endpoints: List<LocalEndpointInfo>,
        notificationsGranted: Boolean,
        ignoringBatteryOptimizations: Boolean,
        companionRunning: Boolean = false,
        notificationListenerGranted: Boolean = false,
    ): String {
        val recam = if (snapshot.serviceRunning) snapshot.recamStatus else probedRecam
        val engineName = if (snapshot.config.engine == VirtualCamEngine.SYSTEM_RECAM) {
            "系统级 ReCam (Root)"
        } else {
            "LSPosed 模块"
        }
        val endpointText = if (endpoints.isEmpty()) {
            "无可用 IPv4"
        } else {
            endpoints.joinToString(", ") { "${it.label} ${it.ipAddress}:${snapshot.config.listenPort}" }
        }
        return buildString {
            appendLine("设备名称：${deviceInfo.deviceName}")
            appendLine("设备厂商：${deviceInfo.brand.canonicalName}（原始：${deviceInfo.rawManufacturer.ifBlank { "-" }} / ${deviceInfo.rawBrand.ifBlank { "-" }}）")
            appendLine("设备型号：${deviceInfo.formattedModelWithCode}")
            appendLine("系统版本：${deviceInfo.androidVersionLabel}${deviceInfo.primaryAbi?.let { " · $it" } ?: ""}")
            appendLine("接收服务：${if (snapshot.serviceRunning) "运行中" else "已停止"} · 端口 ${snapshot.config.listenPort} · 引擎 $engineName")
            appendLine("伴生服务：${if (companionRunning) "运行中" else "已停止"} · localabstract:scrcpy_companion · 协议 v3")
            appendLine("虚拟相机：${if (snapshot.config.enabled) "已开启" else "直通放行"} · 镜头 ${formatLensLabel(snapshot.config.lensFilter)} · 震动同步 ${if (snapshot.config.hapticSyncEnabled) "开启" else "关闭"}")
            if (snapshot.config.engine == VirtualCamEngine.SYSTEM_RECAM) {
                appendLine(
                    "ReCam 状态：Root=${yesNo(recam.rootAvailable)} · 注入=${yesNo(recam.active)}（${recam.hooksInstalled} 钩子）· Feeder=${yesNo(recam.feederRunning)}"
                )
                appendLine(
                    "帧统计：发布 ${recam.publishedFrames} / 消费 ${recam.consumedFrames} / 过滤 ${recam.filteredOutFrames}"
                )
            }
            appendLine("监听地址：$endpointText")
            append("权限与省电：通知${if (notificationsGranted) "已授权" else "未授权"} · 通知使用权${if (notificationListenerGranted) "已授权" else "未授权"} · 电池优化${if (ignoringBatteryOptimizations) "不受限制" else "系统受控"}")
        }
    }

    private fun yesNo(value: Boolean): String = if (value) "正常" else "未就绪"
}
