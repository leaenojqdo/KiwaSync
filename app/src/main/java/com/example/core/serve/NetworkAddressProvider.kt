package com.example.core.serve

import androidx.compose.runtime.Immutable
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Snapshot of a local IPv4-capable network interface suitable for LAN servers and SSDP multicast.
 */
@Immutable
data class NetworkInterfaceInfo(
    val name: String,
    val ipv4Address: String,
    val supportsMulticast: Boolean,
    val isPrivateLan: Boolean,
    val isWifiLike: Boolean,
)

/**
 * Discovers local non-loopback IPv4 addresses and OS interface names (required by `rclone serve dlna`)
 * without requiring location permissions.
 */
object NetworkAddressProvider {
    fun getLocalInterfaces(): List<NetworkInterfaceInfo> = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        buildList {
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val supportsMulticast = runCatching { iface.supportsMulticast() }.getOrDefault(false)
                val isWifiLike = iface.name.startsWith("wlan", ignoreCase = true) ||
                    iface.name.startsWith("ap", ignoreCase = true) ||
                    iface.name.startsWith("eth", ignoreCase = true)
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        add(
                            NetworkInterfaceInfo(
                                name = iface.name,
                                ipv4Address = ip,
                                supportsMulticast = supportsMulticast,
                                isPrivateLan = isPrivateIpv4(ip),
                                isWifiLike = isWifiLike,
                            ),
                        )
                    }
                }
            }
        }
            .distinctBy { "${it.name}:${it.ipv4Address}" }
            .sortedWith(
                compareByDescending<NetworkInterfaceInfo> { it.isWifiLike }
                    .thenByDescending { it.isPrivateLan }
                    .thenByDescending { it.supportsMulticast }
                    .thenBy { it.name }
                    .thenBy { it.ipv4Address },
            )
    }.getOrDefault(emptyList())

    fun getLocalIpv4Addresses(): List<String> =
        getLocalInterfaces().map { it.ipv4Address }.distinct()

    fun findInterfaceNameForIp(ip: String): String? {
        val clean = ip.trim().trim('[', ']')
        if (clean.isEmpty()) return null
        return getLocalInterfaces().firstOrNull { it.ipv4Address == clean }?.name
    }

    /**
     * Checks RFC 1918 private LAN ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`).
     */
    fun isPrivateIpv4(raw: String): Boolean {
        val parts = raw.trim().split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }
}
