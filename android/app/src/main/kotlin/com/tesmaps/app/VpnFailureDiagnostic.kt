package com.tesmaps.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.UserManager

/**
 * Classifies why `VpnService.prepare()` returned `RESULT_CANCELED` on Android 15-17.
 *
 * Per AOSP `com.android.vpndialogs.ConfirmDialog.onCreate()`, the dialog silently calls
 * `finish()` (returning `RESULT_CANCELED` with zero UI) in two cases:
 * 1. `UserManager.DISALLOW_CONFIG_VPN` (`no_config_vpn`) user restriction is active.
 * 2. `VpnManager.getAlwaysOnVpnPackageForUser()` is non-null for another package (e.g.
 *    Proton VPN or VPN by Google set as Always-on, even while disconnected).
 */
object VpnFailureDiagnostic {

    enum class Cause {
        DISALLOW_CONFIG_VPN_POLICY,
        ACTIVE_OR_ALWAYS_ON_VPN,
        HIDDEN_ALWAYS_ON_OR_CANCELED,
    }

    data class Result(
        val cause: Cause,
        val userMessage: String,
    )

    fun diagnose(context: Context): Result {
        val disallowConfigVpn = try {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            um?.userRestrictions?.getBoolean(UserManager.DISALLOW_CONFIG_VPN, false) == true
        } catch (_: Throwable) {
            false
        }

        val hasActiveVpnTransport = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.allNetworks?.any { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            } == true
        } catch (_: Throwable) {
            false
        }

        return classify(
            disallowConfigVpn = disallowConfigVpn,
            hasActiveVpnTransport = hasActiveVpnTransport,
        )
    }

    fun classify(
        disallowConfigVpn: Boolean,
        hasActiveVpnTransport: Boolean,
    ): Result {
        return when {
            disallowConfigVpn -> Result(
                cause = Cause.DISALLOW_CONFIG_VPN_POLICY,
                userMessage = "Android’s settings do not allow a VPN on this phone (DISALLOW_CONFIG_VPN). Start without VPN instead.",
            )
            hasActiveVpnTransport -> Result(
                cause = Cause.ACTIVE_OR_ALWAYS_ON_VPN,
                userMessage = "tesmaps needs Android’s one VPN slot to reach the car. Turn off “Always-on” for the other VPN, then start again.",
            )
            else -> Result(
                cause = Cause.HIDDEN_ALWAYS_ON_OR_CANCELED,
                userMessage = "tesmaps needs Android’s one VPN slot to reach the car. If Android did not ask, turn off “Always-on” for other VPN apps, then start again.",
            )
        }
    }
}
