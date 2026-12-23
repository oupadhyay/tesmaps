package com.tesmaps.net

/**
 * Virtual IP presets for the local `/32` TUN interface plus a direct Hotspot (No VPN) mode
 * for devices where `VpnService` is blocked by an Always-on VPN or `DISALLOW_CONFIG_VPN` policy.
 */
enum class VirtualIpPreset(
    val ip: String,
    val label: String,
    val description: String,
    val requiresVpn: Boolean = true,
) {
    // Android skips its VPN ingress filter only for link-local addresses, so LAN and hotspot clients can reach this one.
    LINK_LOCAL("169.254.77.1", "169.254.77.1", "Default (link-local)", requiresVpn = true),
    QUAD9_LOCAL("9.9.0.1", "9.9.0.1", "Blocked by Android VPN filter", requiresVpn = true),
    BENCHMARK_NET("198.18.0.1", "198.18.0.1", "Blocked by Android VPN filter", requiresVpn = true),
    DIRECT_HOTSPOT("hotspot", "Hotspot (No VPN)", "Direct Pixel hotspot IP", requiresVpn = false);

    companion object {
        val DEFAULT: VirtualIpPreset = LINK_LOCAL

        fun fromIp(ip: String?): VirtualIpPreset {
            return entries.firstOrNull { it.ip == ip } ?: DEFAULT
        }
    }
}
