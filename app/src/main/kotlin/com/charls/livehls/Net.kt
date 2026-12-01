package com.charls.livehls

import java.net.Inet4Address
import java.net.NetworkInterface

object Config {
    const val PORT = 8080
}

class Link(val iface: String, val url: String)

object Net {
    /** All usable IPv4 addresses of this phone as stream links, Wi-Fi / hotspot first. */
    fun links(port: Int, token: String): List<Link> {
        val result = ArrayList<Link>()
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return result
            for (ni in all) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        result.add(Link(ni.name, "http://${addr.hostAddress}:$port/$token/live.m3u8"))
                    }
                }
            }
        } catch (e: Exception) {
            // no network information available
        }
        result.sortBy { if (it.iface.startsWith("wlan") || it.iface.startsWith("swlan") || it.iface.startsWith("ap")) 0 else 1 }
        return result
    }
}
