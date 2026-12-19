package com.fengkaobanli.scrcpycam.stream

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalEndpointInfo(
    val interfaceName: String,
    val ipAddress: String,
    val label: String,
    val priority: Int,
)

/**
 * Enumerates active non-loopback IPv4 addresses, prioritizing EasyTier / Tailscale / WireGuard
 * VPN interfaces (10.x / 100.64-127.x / tun* / wg* / utun*) and Wi-Fi (wlan*).
 */
object NetworkUtils {
    fun listLocalIpv4Endpoints(): List<LocalEndpointInfo> {
        val result = ArrayList<LocalEndpointInfo>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val (label, priority) = classifyInterface(name, ip)
                        result.add(LocalEndpointInfo(name, ip, label, priority))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result.sortedWith(compareBy<LocalEndpointInfo> { it.priority }.thenBy { it.ipAddress })
    }

    private fun classifyInterface(ifName: String, ip: String): Pair<String, Int> {
        val lower = ifName.lowercase()
        val isVpnName = lower.startsWith("tun") || lower.startsWith("tap") ||
            lower.startsWith("wg") || lower.startsWith("tailscale") ||
            lower.startsWith("easytier") || lower.startsWith("ppp")
        val isCgnat = isCgnat100Range(ip)
        return when {
            isVpnName || isCgnat -> "VPN / EasyTier" to 1
            lower.startsWith("wlan") || lower.startsWith("wifi") -> "Wi-Fi" to 2
            lower.startsWith("eth") || lower.startsWith("en") -> "Ethernet" to 3
            ip.startsWith("10.") -> "VPN / Private" to 2
            ip.startsWith("192.168.") -> "LAN / Wi-Fi" to 3
            else -> ifName.ifEmpty { "Network" } to 4
        }
    }

    private fun isCgnat100Range(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val first = parts[0].toIntOrNull() ?: return false
        val second = parts[1].toIntOrNull() ?: return false
        return first == 100 && second in 64..127
    }
}
