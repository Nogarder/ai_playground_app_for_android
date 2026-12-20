package com.aiplayground.host.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Finds directly reachable private LAN IPv4 addresses on Wi-Fi/Ethernet or a
 * hotspot interface. Cellular/VPN/tunnel interfaces are excluded so the local
 * HTTP API is only advertised on local network interfaces.
 */
object LanAddressResolver {
    private val lanInterfaceName = Regex("^(wlan|swlan|ap|eth)[0-9]*$", RegexOption.IGNORE_CASE)

    fun wlanIpv4Addresses(context: Context): List<String> {
        val found = linkedSetOf<String>()
        try {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val network = cm?.activeNetwork
            val capabilities = if (network != null) cm?.getNetworkCapabilities(network) else null
            val isLanTransport = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            if (network != null && isLanTransport) {
                cm?.getLinkProperties(network)?.linkAddresses?.forEach { link ->
                    addIfLanIpv4(found, link.address)
                }
            }
        } catch (_: Throwable) {
            // Fall through to interface-name based discovery (covers hotspot interfaces).
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return found.sorted()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                if (!lanInterfaceName.matches(iface.name)) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    addIfLanIpv4(found, addresses.nextElement())
                }
            }
        } catch (_: Throwable) {
            // Return whatever was found through ConnectivityManager.
        }
        return found.sorted()
    }

    private fun addIfLanIpv4(target: MutableSet<String>, address: java.net.InetAddress) {
        if (address !is Inet4Address) return
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress) return
        val host = address.hostAddress ?: return
        target += host
    }
}
