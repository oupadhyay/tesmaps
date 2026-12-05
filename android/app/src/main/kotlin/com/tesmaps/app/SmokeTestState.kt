package com.tesmaps.app

import android.content.Context
import com.tesmaps.audio.AudioMetrics
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.net.VirtualIpPreset
import com.tesmaps.net.WebTransportBridge
import com.tesmaps.telemetry.TelemetryRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class StageHealth {
    OFF,
    PENDING,
    OK,
    ERROR,
}

data class SmokeTestUiState(
    val pairingCode: String = "",
    val targetUrl: String = "https://ojasw.dev/tesmaps",
    val virtualIpPreset: VirtualIpPreset = VirtualIpPreset.DEFAULT,
    val videoPreset: VideoPreset = VideoPreset.DEFAULT,
    val hfpPaddingMs: Int = HfpScoAudioManager.DEFAULT_PADDING_MS,
    val isServerRunning: Boolean = false,
    val isNativeLibraryLoaded: Boolean = WebTransportBridge.isNativeLoaded,
    val certSummary: String = "",

    // 5-stage live status strip
    val vpnStage: StageHealth = StageHealth.OFF,
    val wtStage: StageHealth = StageHealth.OFF,
    val clientStage: StageHealth = StageHealth.OFF,
    val videoStage: StageHealth = StageHealth.OFF,
    val audioStage: StageHealth = StageHealth.OFF,

    val clientAddress: String? = null,
    val statusDetail: String? = null,
    val lastSmokeResult: String = "Idle",
    val isWebAudioTestRunning: Boolean = false,
    val isHfpTestRunning: Boolean = false,
    val activeMicModeLabel: String? = null,

    // Live compact metrics
    val videoSentFps: Int = 0,
    val videoEncodedFps: Int = 0,
    val videoDrops: Long = 0L,
    val scoLatencyMs: Long = -1L,
    val micRmsDbfs: Double = AudioMetrics.MIN_DBFS,
    val micStartupMs: Long = -1L,
    val jvmHeapMb: Double = 0.0,
    val pssMb: Double = 0.0,
    val batteryPct: Int = -1,
    val wakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val browserRttMs: Double? = null,
    val lastTouchSummary: String = "--",
)

/**
 * Process-scoped holder shared cleanly between [SmokeTestForegroundService] and [MainActivity].
 */
object TesmapsRuntime {
    private val _uiState = MutableStateFlow(SmokeTestUiState())
    val uiState: StateFlow<SmokeTestUiState> = _uiState.asStateFlow()

    @Volatile
    private var pairingStore: PairingStore? = null

    @Volatile
    private var telemetryRecorder: TelemetryRecorder? = null

    private val initLock = Any()

    fun ensureInitialized(context: Context) {
        if (pairingStore != null && telemetryRecorder != null) return
        synchronized(initLock) {
            if (pairingStore == null) {
                val store = PairingStore(context)
                pairingStore = store
                val code = store.getOrCreatePairingCode()
                val ip = store.getVirtualIpPreset()
                val video = store.getVideoPreset()
                val pad = store.getHfpPaddingMs()
                _uiState.update {
                    it.copy(
                        pairingCode = code,
                        virtualIpPreset = ip,
                        videoPreset = video,
                        hfpPaddingMs = pad,
                        isNativeLibraryLoaded = WebTransportBridge.isNativeLoaded,
                        certSummary = queryCertSummary(code, ip.ip),
                    )
                }
            }
            if (telemetryRecorder == null) {
                telemetryRecorder = TelemetryRecorder(context)
            }
        }
    }

    fun store(context: Context): PairingStore {
        ensureInitialized(context)
        return pairingStore!!
    }

    fun telemetry(context: Context): TelemetryRecorder {
        ensureInitialized(context)
        return telemetryRecorder!!
    }

    fun updateState(transform: (SmokeTestUiState) -> SmokeTestUiState) {
        _uiState.update(transform)
    }

    fun queryCertSummary(secret: String, virtualIp: String): String {
        if (!WebTransportBridge.isNativeLoaded) {
            return "Native libtesmaps_wt.so pending"
        }
        val raw = WebTransportBridge().getCertInfoJson(secret, virtualIp)
        return try {
            val obj = Json.parseToJsonElement(raw).jsonObject
            val loaded = obj["loaded"]?.jsonPrimitive?.booleanOrNull ?: false
            if (!loaded) {
                obj["error"]?.jsonPrimitive?.content ?: "Native cert unavailable"
            } else {
                val epoch = obj["epoch"]?.jsonPrimitive?.longOrNull
                val hash = obj["sha256Hex"]?.jsonPrimitive?.content
                if (epoch != null && !hash.isNullOrBlank()) {
                    "Cert ep $epoch | ${hash.take(16)}..."
                } else {
                    raw.take(72)
                }
            }
        } catch (_: Throwable) {
            if (raw.length > 72) raw.take(72) + "..." else raw
        }
    }
}
