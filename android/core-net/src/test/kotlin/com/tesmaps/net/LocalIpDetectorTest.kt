package com.tesmaps.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [LocalIpDetector] hotspot/LAN IPv4 interface selection.
 */
class LocalIpDetectorTest {

    @Test
    fun prefersWifiHotspotInterfaceOverRegularWifiAndCellular() {
        // Arrange
        val candidates = listOf(
            LocalIpDetector.InterfaceCandidate("lo", "127.0.0.1", isUp = true, isLoopback = true),
            LocalIpDetector.InterfaceCandidate("rmnet_data0", "10.120.5.8", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("wlan0", "192.168.1.44", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("ap0", "192.168.43.1", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("tun0", "9.9.0.1", isUp = true, isLoopback = false),
        )

        // Act
        val detected = LocalIpDetector.selectBestIp(candidates)

        // Assert
        assertEquals("192.168.43.1", detected?.ip)
        assertEquals("ap0", detected?.interfaceName)
        assertTrue(detected?.isHotspotInterface == true)
    }

    @Test
    fun recognizesPixelBridgeAndSecondaryWlanHotspotInterfaces() {
        // Arrange
        val candidates = listOf(
            LocalIpDetector.InterfaceCandidate("wlan0", "192.168.1.50", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("ap_br_wlan2", "192.168.179.1", isUp = true, isLoopback = false),
        )

        // Act
        val detected = LocalIpDetector.selectBestIp(candidates)

        // Assert
        assertEquals("192.168.179.1", detected?.ip)
        assertEquals("ap_br_wlan2", detected?.interfaceName)
        assertTrue(detected?.isHotspotInterface == true)
    }

    @Test
    fun fallsBackToWifiOrEmulatorEthWhenHotspotNotActive() {
        // Arrange
        val candidates = listOf(
            LocalIpDetector.InterfaceCandidate("lo", "127.0.0.1", isUp = true, isLoopback = true),
            LocalIpDetector.InterfaceCandidate("rmnet0", "100.64.1.2", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("eth0", "10.0.2.15", isUp = true, isLoopback = false),
        )

        // Act
        val detected = LocalIpDetector.selectBestIp(candidates)

        // Assert
        assertEquals("10.0.2.15", detected?.ip)
        assertEquals("eth0", detected?.interfaceName)
        assertFalse(detected?.isHotspotInterface == true)
    }

    @Test
    fun ignoresDownCellularLoopbackAndTunnelInterfaces() {
        // Arrange
        val candidates = listOf(
            LocalIpDetector.InterfaceCandidate("ap0", "192.168.43.1", isUp = false, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("lo", "127.0.0.1", isUp = true, isLoopback = true),
            LocalIpDetector.InterfaceCandidate("rmnet_data1", "10.1.2.3", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("tun0", "9.9.0.1", isUp = true, isLoopback = false),
            LocalIpDetector.InterfaceCandidate("dummy0", "192.0.2.1", isUp = true, isLoopback = false),
        )

        // Act
        val detected = LocalIpDetector.selectBestIp(candidates)

        // Assert
        assertNull(detected)
    }

    @Test
    fun virtualIpPresetDirectHotspotDoesNotRequireVpn() {
        assertFalse(VirtualIpPreset.DIRECT_HOTSPOT.requiresVpn)
        assertTrue(VirtualIpPreset.QUAD9_LOCAL.requiresVpn)
        assertEquals(VirtualIpPreset.DIRECT_HOTSPOT, VirtualIpPreset.fromIp("hotspot"))
    }
}
