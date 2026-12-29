package com.example.core.serve

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    val interfaceIndex: Int = 0,
    val interfaceMtu: Int = 0,
    val ipv4PrefixLength: Int = 0,
)

/**
 * Discovers local non-loopback IPv4 addresses and OS interface names (required by `rclone serve dlna`)
 * without requiring location permissions.
 */
object NetworkAddressProvider {

    /**
     * Returns only Android's active default Wi-Fi interface. No VPN, cellular,
     * Ethernet, hotspot, or all-interface fallback is allowed for DLNA.
     */
    fun getActiveWifiInterface(context: Context): NetworkInterfaceInfo? = runCatching {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null

        val linkProperties = connectivity.getLinkProperties(network) ?: return null
        val interfaceName = linkProperties.interfaceName?.takeIf { it.isNotBlank() } ?: return null
        val networkInterface = java.net.NetworkInterface.getByName(interfaceName) ?: return null
        if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) return null
        val supportsMulticast = runCatching { networkInterface.supportsMulticast() }.getOrDefault(false)
        if (!supportsMulticast) return null

        val ipv4LinkAddress = linkProperties.linkAddresses.firstOrNull { linkAddress ->
            val address = linkAddress.address
            address is Inet4Address && !address.isLoopbackAddress &&
                !address.isLinkLocalAddress && isPrivateIpv4(address.hostAddress ?: "")
        } ?: return null
        val ipv4 = ipv4LinkAddress.address as Inet4Address

        NetworkInterfaceInfo(
            name = interfaceName,
            ipv4Address = ipv4.hostAddress ?: return null,
            supportsMulticast = true,
            isPrivateLan = true,
            isWifiLike = true,
            interfaceIndex = networkInterface.index,
            interfaceMtu = networkInterface.mtu,
            ipv4PrefixLength = ipv4LinkAddress.prefixLength,
        )
    }.getOrNull()

    fun safeDlnaWifiCandidates(interfaces: List<NetworkInterfaceInfo>): List<NetworkInterfaceInfo> =
        interfaces.filter { it.isWifiLike && it.isPrivateLan && it.supportsMulticast }
            .distinctBy { it.name to it.ipv4Address }

    fun getLocalInterfaces(): List<NetworkInterfaceInfo> = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        buildList {
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val supportsMulticast = runCatching { iface.supportsMulticast() }.getOrDefault(false)
                val isWifiLike = iface.name.startsWith("wlan", ignoreCase = true) ||
                    iface.name.startsWith("ap", ignoreCase = true)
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
