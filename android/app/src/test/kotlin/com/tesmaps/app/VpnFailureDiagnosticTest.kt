package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [VpnFailureDiagnostic] root-cause classification.
 */
class VpnFailureDiagnosticTest {

    @Test
    fun classifiesDisallowConfigVpnRestrictionFirst() {
        // Arrange & Act
        val diag = VpnFailureDiagnostic.classify(
            disallowConfigVpn = true,
            hasActiveVpnTransport = true,
        )

        // Assert
        assertEquals(VpnFailureDiagnostic.Cause.DISALLOW_CONFIG_VPN_POLICY, diag.cause)
        assertTrue(diag.userMessage.contains("DISALLOW_CONFIG_VPN"))
        assertTrue(diag.userMessage.contains("Hotspot (No VPN)"))
    }

    @Test
    fun classifiesActiveCompetingVpnTransport() {
        // Arrange & Act
        val diag = VpnFailureDiagnostic.classify(
            disallowConfigVpn = false,
            hasActiveVpnTransport = true,
        )

        // Assert
        assertEquals(VpnFailureDiagnostic.Cause.ACTIVE_OR_ALWAYS_ON_VPN, diag.cause)
        assertTrue(diag.userMessage.contains("Always-on"))
    }

    @Test
    fun classifiesSilentCancelWithoutActiveTransportAsHiddenAlwaysOnOrCanceled() {
        // Arrange & Act
        val diag = VpnFailureDiagnostic.classify(
            disallowConfigVpn = false,
            hasActiveVpnTransport = false,
        )

        // Assert
        assertEquals(VpnFailureDiagnostic.Cause.HIDDEN_ALWAYS_ON_OR_CANCELED, diag.cause)
        assertTrue(diag.userMessage.contains("Always-on for other VPN apps"))
        assertTrue(diag.userMessage.contains("Hotspot (No VPN)"))
    }
}
