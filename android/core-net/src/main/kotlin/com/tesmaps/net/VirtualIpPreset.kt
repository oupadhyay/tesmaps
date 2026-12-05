package com.tesmaps.net

/**
 * Non-RFC1918 local virtual IP presets bound to the pixel TUN interface (/32, no default route)
 * so Tesla Chromium 148 can reach the phone over the Wi-Fi hotspot while in Drive.
 */
enum class VirtualIpPreset(
    val ip: String,
    val label: String,
    val description: String,
) {
    QUAD9_LOCAL("9.9.0.1", "9.9.0.1", "Default (non-RFC1918)"),
    BENCHMARK_NET("198.18.0.1", "198.18.0.1", "RFC 2544 benchmark"),
    LINK_LOCAL("169.254.77.1", "169.254.77.1", "Link-local fallback");

    companion object {
        val DEFAULT: VirtualIpPreset = QUAD9_LOCAL

        fun fromIp(ip: String?): VirtualIpPreset {
            return entries.firstOrNull { it.ip == ip } ?: DEFAULT
        }
    }
}
