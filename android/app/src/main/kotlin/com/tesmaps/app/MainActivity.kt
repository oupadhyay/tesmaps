package com.tesmaps.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tesmaps.app.ui.SignActions
import com.tesmaps.app.ui.SignScreen
import com.tesmaps.net.TesmapsVpnService
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset

class MainActivity : ComponentActivity() {

    private var pendingStartAfterPermissions = false

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        if (pendingStartAfterPermissions) {
            pendingStartAfterPermissions = false
            prepareVpnAndStart()
        }
    }

    private val vpnPrepareLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val state = TesmapsRuntime.uiState.value
            launchSmokeServer(useVpn = true, targetIp = state.virtualIpPreset.ip)
        } else {
            val diag = VpnFailureDiagnostic.diagnose(this)
            TesmapsRuntime.updateState {
                it.copy(
                    vpnStage = StageHealth.ERROR,
                    statusDetail = diag.userMessage,
                    vpnBlock = diag.cause,
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TesmapsRuntime.ensureInitialized(this)

        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val actions = SignActions(
            toggleServer = ::handleToggleServer,
            copyPairingCode = ::handleCopyPairingCode,
            newPairingCode = ::handleRegeneratePairingCode,
            selectAddress = ::handleSelectVirtualIp,
            selectResolution = ::handleSelectVideoPreset,
            selectTransport = ::handleSelectTransport,
            selectSource = ::handleSelectVideoSource,
            setFlag = { flag, on -> TesmapsRuntime.setTuning(this, TesmapsRuntime.tuning.value.with(flag, on)) },
            changeVoicePause = ::handleChangeHfpPadding,
            testWebAudio = { SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_TEST_WEBAUDIO) },
            testBluetoothAudio = ::handleTestHfpSco,
            testCarMicrophone = { handleMicProbe(SmokeTestForegroundService.ACTION_TEST_MIC_SCO) },
            testPhoneMicrophone = { handleMicProbe(SmokeTestForegroundService.ACTION_TEST_MIC_PIXEL) },
            refreshPicture = { SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_FORCE_IDR) },
            exportReport = ::handleExportTelemetry,
            openVpnSettings = ::handleOpenVpnSettings,
            startWithoutVpn = ::handleSwitchToHotspotMode,
        )
        setContent {
            val uiState by TesmapsRuntime.uiState.collectAsStateWithLifecycle()
            SignScreen(uiState, BuildConfig.VERSION_NAME, actions) { dark ->
                bars.isAppearanceLightStatusBars = dark
                bars.isAppearanceLightNavigationBars = dark
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val state = TesmapsRuntime.uiState.value
        if (!state.isServerRunning && !state.virtualIpPreset.requiresVpn) {
            refreshResolvedHost(state.virtualIpPreset, state.pairingCode)
        }
    }

    private fun handleToggleServer() {
        val state = TesmapsRuntime.uiState.value
        if (state.isServerRunning) {
            SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_STOP)
            return
        }
        val missing = missingRuntimePermissions()
        if (missing.isNotEmpty()) {
            pendingStartAfterPermissions = true
            runtimePermissionsLauncher.launch(missing.toTypedArray())
        } else {
            prepareVpnAndStart()
        }
    }

    private fun prepareVpnAndStart() {
        val state = TesmapsRuntime.uiState.value
        if (!state.virtualIpPreset.requiresVpn) {
            val (resolvedIp, resolvedLabel) = TesmapsRuntime.resolveHostForPreset(state.virtualIpPreset)
            if (resolvedIp.isBlank()) {
                val msg = "Turn on this phone’s Wi-Fi hotspot, then start again."
                TesmapsRuntime.updateState {
                    it.copy(
                        vpnStage = StageHealth.ERROR,
                        resolvedHostIp = "",
                        resolvedHostLabel = resolvedLabel,
                        certSummary = TesmapsRuntime.queryCertSummary(state.pairingCode, ""),
                        statusDetail = msg,
                        vpnBlock = null,
                    )
                }
                return
            }
            TesmapsRuntime.updateState {
                it.copy(
                    resolvedHostIp = resolvedIp,
                    resolvedHostLabel = resolvedLabel,
                    certSummary = TesmapsRuntime.queryCertSummary(state.pairingCode, resolvedIp),
                    vpnBlock = null,
                )
            }
            launchSmokeServer(useVpn = false, targetIp = resolvedIp)
            return
        }

        val prepareIntent = TesmapsVpnService.prepareIntent(this)
        if (prepareIntent != null) {
            vpnPrepareLauncher.launch(prepareIntent)
        } else {
            launchSmokeServer(useVpn = true, targetIp = state.virtualIpPreset.ip)
        }
    }

    private fun launchSmokeServer(useVpn: Boolean, targetIp: String) {
        val state = TesmapsRuntime.uiState.value
        val persistedPreset = TesmapsRuntime.store(this).getVideoPreset()
        TesmapsRuntime.updateState { it.copy(vpnBlock = null, videoPreset = persistedPreset) }
        SmokeTestForegroundService.startServer(
            context = this,
            pairingCode = state.pairingCode,
            virtualIp = state.virtualIpPreset,
            targetIp = targetIp,
            useVpn = useVpn,
            videoPreset = persistedPreset,
            hfpPaddingMs = state.hfpPaddingMs,
        )
    }

    private fun handleOpenVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not open VPN Settings: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleSwitchToHotspotMode() {
        if (TesmapsRuntime.uiState.value.isServerRunning) return
        handleSelectVirtualIp(VirtualIpPreset.DIRECT_HOTSPOT)
        handleToggleServer()
    }

    private fun refreshResolvedHost(preset: VirtualIpPreset, pairingCode: String) {
        val (resolvedIp, resolvedLabel) = TesmapsRuntime.resolveHostForPreset(preset)
        TesmapsRuntime.updateState {
            it.copy(
                virtualIpPreset = preset,
                resolvedHostIp = resolvedIp,
                resolvedHostLabel = resolvedLabel,
                certSummary = TesmapsRuntime.queryCertSummary(pairingCode, resolvedIp),
            )
        }
    }

    private fun handleCopyPairingCode() {
        val code = TesmapsRuntime.uiState.value.pairingCode
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("tesmaps pairing code", code))
        Toast.makeText(this, "Copied $code", Toast.LENGTH_SHORT).show()
    }

    private fun handleRegeneratePairingCode() {
        if (TesmapsRuntime.uiState.value.isServerRunning) return
        val fresh = TesmapsRuntime.store(this).regeneratePairingCode()
        val state = TesmapsRuntime.uiState.value
        val (resolvedIp, resolvedLabel) = TesmapsRuntime.resolveHostForPreset(state.virtualIpPreset)
        TesmapsRuntime.updateState {
            it.copy(
                pairingCode = fresh,
                resolvedHostIp = resolvedIp,
                resolvedHostLabel = resolvedLabel,
                certSummary = TesmapsRuntime.queryCertSummary(fresh, resolvedIp),
            )
        }
    }

    private fun handleSelectVirtualIp(preset: VirtualIpPreset) {
        if (TesmapsRuntime.uiState.value.isServerRunning) return
        TesmapsRuntime.store(this).setVirtualIpPreset(preset)
        val code = TesmapsRuntime.uiState.value.pairingCode
        val (resolvedIp, resolvedLabel) = TesmapsRuntime.resolveHostForPreset(preset)
        TesmapsRuntime.updateState {
            it.copy(
                virtualIpPreset = preset,
                resolvedHostIp = resolvedIp,
                resolvedHostLabel = resolvedLabel,
                vpnBlock = null,
                vpnStage = StageHealth.OFF,
                statusDetail = null,
                certSummary = TesmapsRuntime.queryCertSummary(code, resolvedIp),
            )
        }
    }

    private fun handleSelectVideoPreset(preset: VideoPreset) {
        TesmapsRuntime.store(this).chooseVideoPreset(preset)
        TesmapsRuntime.updateState { it.copy(videoPreset = preset) }
        if (TesmapsRuntime.uiState.value.isServerRunning) {
            SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_UPDATE_VIDEO_PRESET) {
                putExtra(SmokeTestForegroundService.EXTRA_VIDEO_PRESET, preset.id)
            }
        }
    }

    private fun handleSelectTransport(mode: TransportMode) {
        TesmapsRuntime.store(this).setTransportMode(mode)
        TesmapsRuntime.updateState { it.copy(transportMode = mode) }
        if (TesmapsRuntime.uiState.value.isServerRunning) {
            SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_UPDATE_TRANSPORT)
        }
    }

    private fun handleSelectVideoSource(source: VideoSourceKind) {
        TesmapsRuntime.store(this).setVideoSource(source)
        TesmapsRuntime.updateState { it.copy(videoSource = source) }
        if (TesmapsRuntime.uiState.value.isServerRunning) {
            SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_UPDATE_VIDEO_SOURCE)
        }
    }

    private fun handleChangeHfpPadding(paddingMs: Int) {
        TesmapsRuntime.store(this).setHfpPaddingMs(paddingMs)
        TesmapsRuntime.updateState { it.copy(hfpPaddingMs = paddingMs) }
        if (TesmapsRuntime.uiState.value.isServerRunning) {
            SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_UPDATE_HFP_PADDING) {
                putExtra(SmokeTestForegroundService.EXTRA_HFP_PADDING_MS, paddingMs)
            }
        }
    }

    private fun handleTestHfpSco() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            runtimePermissionsLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            Toast.makeText(this, "Grant Nearby Devices (Bluetooth) permission and retry", Toast.LENGTH_SHORT).show()
            return
        }
        SmokeTestForegroundService.sendAction(this, SmokeTestForegroundService.ACTION_TEST_HFP_SCO)
    }

    private fun handleMicProbe(action: String) {
        val needed = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (action == SmokeTestForegroundService.ACTION_TEST_MIC_SCO &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
            Toast.makeText(this, "Grant Microphone/Bluetooth permission and retry", Toast.LENGTH_SHORT).show()
            return
        }
        SmokeTestForegroundService.sendAction(this, action)
    }

    private fun handleExportTelemetry() {
        try {
            val intent = TesmapsRuntime.telemetry(this).createShareIntent()
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Export failed: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun missingRuntimePermissions(): List<String> {
        val required = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return required.filterNot(::hasPermission)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
