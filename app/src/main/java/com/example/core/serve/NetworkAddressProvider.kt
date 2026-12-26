package com.example.core.serve

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Discovers local non-loopback IPv4 addresses without requiring location permissions.
 */
object NetworkAddressProvider {
    fun getLocalIpv4Addresses(): List<String> = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        buildList {
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let(::add)
                    }
                }
            }
        }.distinct().sorted()
    }.getOrDefault(emptyList())
}
