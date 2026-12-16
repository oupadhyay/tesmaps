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
    QUAD9_LOCAL("9.9.0.1", "9.9.0.1", "Default (non-RFC1918)", requiresVpn = true),
    BENCHMARK_NET("198.18.0.1", "198.18.0.1", "RFC 2544 benchmark", requiresVpn = true),
    LINK_LOCAL("169.254.77.1", "169.254.77.1", "Link-local fallback", requiresVpn = true),
    DIRECT_HOTSPOT("hotspot", "Hotspot (No VPN)", "Direct Pixel hotspot IP", requiresVpn = false);

    companion object {
        val DEFAULT: VirtualIpPreset = QUAD9_LOCAL

        fun fromIp(ip: String?): VirtualIpPreset {
            return entries.firstOrNull { it.ip == ip } ?: DEFAULT
        }
    }
}
