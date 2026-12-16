package com.tesmaps.net

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Detects the active local Wi-Fi Hotspot (or fallback LAN/Wi-Fi) IPv4 address directly from
 * Linux/Android network interfaces so Phase 0 can run without `VpnService` when VPN creation
 * is restricted by `DISALLOW_CONFIG_VPN` or an Always-on VPN profile.
 */
object LocalIpDetector {

    data class InterfaceCandidate(
        val interfaceName: String,
        val ip: String,
        val isUp: Boolean,
        val isLoopback: Boolean,
    )

    data class DetectedIp(
        val ip: String,
        val interfaceName: String,
        val isHotspotInterface: Boolean,
    )

    private val hotspotExactOrPrefix = listOf(
        "ap0",
        "ap1",
        "ap_br_",
        "swlan",
        "softap",
        "wifi-ap",
        "wlan1",
        "wlan2",
        "wlan3",
    )

    private val tetherPrefix = listOf(
        "rndis",
        "usb",
        "ncm",
        "bt-pan",
    )

    private val excludedPrefix = listOf(
        "lo",
        "tun",
        "tap",
        "dummy",
        "rmnet",
        "ccmni",
        "pdp",
        "v4-",
        "clat",
        "sit",
        "ip6",
        "gre",
    )

    fun detectHotspotOrLanIp(): DetectedIp? {
        val candidates = mutableListOf<InterfaceCandidate>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: Throwable) {
            null
        } ?: return null

        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isUp = try {
                iface.isUp
            } catch (_: Throwable) {
                false
            }
            val isLoopback = try {
                iface.isLoopback
            } catch (_: Throwable) {
                true
            }
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val hostAddr = addr.hostAddress ?: continue
                    candidates.add(
                        InterfaceCandidate(
                            interfaceName = iface.name.orEmpty(),
                            ip = hostAddr,
                            isUp = isUp,
                            isLoopback = isLoopback,
                        )
                    )
                }
            }
        }
        return selectBestIp(candidates)
    }

    fun selectBestIp(candidates: List<InterfaceCandidate>): DetectedIp? {
        val eligible = candidates.filter { c ->
            c.isUp &&
                !c.isLoopback &&
                c.ip.isNotBlank() &&
                !c.ip.startsWith("127.") &&
                !isExcludedInterface(c.interfaceName)
        }
        if (eligible.isEmpty()) return null

        val ranked = eligible.sortedWith(
            compareBy<InterfaceCandidate> { priorityOf(it.interfaceName, it.ip) }
                .thenBy { it.interfaceName }
        )
        val best = ranked.first()
        return DetectedIp(
            ip = best.ip,
            interfaceName = best.interfaceName,
            isHotspotInterface = isHotspotName(best.interfaceName),
        )
    }

    private fun isExcludedInterface(name: String): Boolean {
        val lower = name.lowercase()
        return excludedPrefix.any { lower.startsWith(it) }
    }

    private fun isHotspotName(name: String): Boolean {
        val lower = name.lowercase()
        return hotspotExactOrPrefix.any { lower == it || lower.startsWith(it) }
    }

    private fun priorityOf(name: String, ip: String): Int {
        val lower = name.lowercase()
        val linkLocalPenalty = if (ip.startsWith("169.254.")) 50 else 0
        val base = when {
            isHotspotName(lower) -> 0
            tetherPrefix.any { lower.startsWith(it) } -> 10
            lower.startsWith("wlan") -> 20
            lower.startsWith("eth") -> 30
            else -> 40
        }
        return base + linkLocalPenalty
    }
}
