package com.tesmaps.net

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/**
 * Local-only [VpnService] that binds a configurable non-RFC1918 IPv4 /32 address
 * (default `9.9.0.1`, presets `198.18.0.1` and `169.254.77.1`) with MTU 1500 and
 * intentionally NO `0.0.0.0/0` default route so Pixel cellular data stays completely untouched.
 */
class TesmapsVpnService : VpnService() {

    data class VpnState(
        val isRunning: Boolean = false,
        val virtualIp: String = VirtualIpPreset.DEFAULT.ip,
        val lastError: String? = null,
    )

    private var tunInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardownInterface()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val targetIp = intent?.getStringExtra(EXTRA_VIRTUAL_IP)
                    ?.takeIf { it.isNotBlank() }
                    ?: VirtualIpPreset.DEFAULT.ip
                establishInterface(targetIp)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun establishInterface(virtualIp: String) {
        teardownInterface(updateState = false)
        try {
            val builder = Builder()
                .setSession(SESSION_NAME)
                .addAddress(virtualIp, 32)
                .setMtu(MTU)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            // Explicitly omit addRoute("0.0.0.0", 0) and addDnsServer(...) so all cellular
            // and internet traffic bypasses this interface completely.
            val pfd = builder.establish()
            if (pfd == null) {
                val msg = "VpnService.Builder.establish() returned null (VPN permission revoked or missing)"
                Log.e(TAG, msg)
                _state.value = VpnState(isRunning = false, virtualIp = virtualIp, lastError = msg)
                stopSelf()
                return
            }

            tunInterface = pfd
            _state.value = VpnState(isRunning = true, virtualIp = virtualIp, lastError = null)
            Log.i(TAG, "Established local VPN interface at $virtualIp/32 (MTU $MTU, no default route)")
        } catch (t: Throwable) {
            val msg = "Failed to bind VPN IP $virtualIp: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, msg, t)
            _state.value = VpnState(isRunning = false, virtualIp = virtualIp, lastError = msg)
            stopSelf()
        }
    }

    private fun teardownInterface(updateState: Boolean = true) {
        val current = tunInterface
        tunInterface = null
        if (current != null) {
            try {
                current.close()
            } catch (e: IOException) {
                Log.w(TAG, "Error closing TUN ParcelFileDescriptor", e)
            }
        }
        if (updateState) {
            _state.value = _state.value.copy(isRunning = false)
        }
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        teardownInterface(updateState = false)
        _state.value = _state.value.copy(
            isRunning = false,
            lastError = "VPN revoked by Android system",
        )
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardownInterface()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TesmapsVpnService"
        private const val SESSION_NAME = "tesmaps"
        private const val MTU = 1500

        const val ACTION_START = "com.tesmaps.net.action.VPN_START"
        const val ACTION_STOP = "com.tesmaps.net.action.VPN_STOP"
        const val EXTRA_VIRTUAL_IP = "com.tesmaps.net.extra.VIRTUAL_IP"

        private val _state = MutableStateFlow(VpnState())
        val state: StateFlow<VpnState> = _state.asStateFlow()

        fun prepareIntent(context: Context): Intent? = VpnService.prepare(context)

        fun startVpn(context: Context, virtualIp: String = VirtualIpPreset.DEFAULT.ip) {
            val intent = Intent(context, TesmapsVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_VIRTUAL_IP, virtualIp)
            }
            context.startService(intent)
        }

        fun stopVpn(context: Context) {
            val intent = Intent(context, TesmapsVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
