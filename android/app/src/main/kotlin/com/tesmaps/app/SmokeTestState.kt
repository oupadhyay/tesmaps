package com.tesmaps.app

import android.content.Context
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.net.LocalIpDetector
import com.tesmaps.net.TlsIdentity
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset
import com.tesmaps.net.WebTransportBridge
import com.tesmaps.telemetry.TelemetryRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

enum class StageHealth {
    OFF,
    PENDING,
    OK,
    ERROR,
}

data class SmokeTestUiState(
    val pairingCode: String = "",
    val targetUrl: String = "https://oupadhyay.github.io/tesmaps/",
    val virtualIpPreset: VirtualIpPreset = VirtualIpPreset.DEFAULT,
    val resolvedHostIp: String = VirtualIpPreset.DEFAULT.ip,
    val resolvedHostLabel: String = VirtualIpPreset.DEFAULT.ip,
    val vpnBlock: VpnFailureDiagnostic.Cause? = null,
    val videoPreset: VideoPreset = VideoPreset.DEFAULT,
    val transportMode: TransportMode = TransportMode.WEBTRANSPORT,
    val videoSource: VideoSourceKind = VideoSourceKind.TEST_PATTERN,
    val flowControl: Boolean = true,
    val hfpPaddingMs: Int = HfpScoAudioManager.DEFAULT_PADDING_MS,
    val isServerRunning: Boolean = false,
    val isNativeLibraryLoaded: Boolean = WebTransportBridge.isNativeLoaded,
    val certSummary: String = "",

    // 5-stage live status strip
    val vpnStage: StageHealth = StageHealth.OFF,
    val wtStage: StageHealth = StageHealth.OFF,
    val webStage: StageHealth = StageHealth.OFF,
    val clientStage: StageHealth = StageHealth.OFF,
    val videoStage: StageHealth = StageHealth.OFF,
    val audioStage: StageHealth = StageHealth.OFF,

    val carLink: CarLink = CarLink.NONE,
    /** The link in use. The page can leave the selected one by itself. */
    val connectedOver: TransportMode? = null,
    /** The last session ended because no car came. */
    val stoppedWithoutCar: Boolean = false,
    val statusDetail: String? = null,
    val lastSmokeResult: String = "Idle",
    val isWebAudioTestRunning: Boolean = false,
    val isHfpTestRunning: Boolean = false,
    val activeMicModeLabel: String? = null,

    // Updated only while the screen shows them. The exported report has the rest.
    val videoSentFps: Int = 0,
    val videoDrops: Long = 0L,
    val pssMb: Double = 0.0,
    val browserRttMs: Double? = null,
)

/**
 * Process-scoped holder shared cleanly between [SmokeTestForegroundService] and [MainActivity].
 */
object TesmapsRuntime {
    private val _uiState = MutableStateFlow(SmokeTestUiState())
    val uiState: StateFlow<SmokeTestUiState> = _uiState.asStateFlow()

    /** The activity stops collecting when the screen turns off or another app covers it. */
    val screenVisible: Flow<Boolean> = _uiState.subscriptionCount.map { it > 0 }.distinctUntilChanged()

    @Volatile
    private var pairingStore: PairingStore? = null

    @Volatile
    private var telemetryRecorder: TelemetryRecorder? = null

    private val _tuning = MutableStateFlow(Tuning())
    val tuning: StateFlow<Tuning> = _tuning.asStateFlow()

    private val initLock = Any()

    const val WEB_PORT = 8443

    /** Certificate for the phone-hosted page, installed by `tools/setup-web-cert.ps1`. */
    fun webIdentity(context: Context): TlsIdentity? = TlsIdentity.load(File(context.filesDir, "tls"))

    /** Head unit certificate for Android Auto, installed by `tools/fetch-aa-identity.ps1`. */
    fun headUnitIdentityDir(context: Context): File = File(context.filesDir, "headunit")

    fun webClientUrl(identity: TlsIdentity): String = "https://${identity.hostName}:$WEB_PORT/"

    fun ensureInitialized(context: Context) {
        if (pairingStore != null && telemetryRecorder != null) return
        synchronized(initLock) {
            if (pairingStore == null) {
                val store = PairingStore(context)
                pairingStore = store
                _tuning.value = store.getTuning()
                val code = store.getOrCreatePairingCode()
                val ip = store.getVirtualIpPreset()
                val video = store.getVideoPreset()
                val pad = store.getHfpPaddingMs()
                val (resolvedIp, resolvedLabel) = resolveHostForPreset(ip)
                val webUrl = runCatching { webIdentity(context)?.let(::webClientUrl) }.getOrNull()
                _uiState.update {
                    it.copy(
                        targetUrl = webUrl ?: it.targetUrl,
                        pairingCode = code,
                        virtualIpPreset = ip,
                        resolvedHostIp = resolvedIp,
                        resolvedHostLabel = resolvedLabel,
                        videoPreset = video,
                        transportMode = store.getTransportMode(),
                        videoSource = store.getVideoSource(),
                        flowControl = _tuning.value.flowControl,
                        hfpPaddingMs = pad,
                        isNativeLibraryLoaded = WebTransportBridge.isNativeLoaded,
                        certSummary = queryCertSummary(code, resolvedIp),
                    )
                }
            }
            if (telemetryRecorder == null) {
                telemetryRecorder = TelemetryRecorder(
                    context,
                    appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    secrets = { listOfNotNull(pairingStore?.getOrCreatePairingCode()) },
                )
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

    fun setTuning(context: Context, tuning: Tuning) {
        store(context).setTuning(tuning)
        _tuning.value = tuning
        updateState { it.copy(flowControl = tuning.flowControl) }
        telemetry(context).recordEvent("tuning", tuning.toString())
    }

    fun updateState(transform: (SmokeTestUiState) -> SmokeTestUiState) {
        _uiState.update(transform)
    }

    fun resolveHostForPreset(preset: VirtualIpPreset): Pair<String, String> {
        if (preset.requiresVpn) {
            return preset.ip to preset.ip
        }
        val detected = LocalIpDetector.detectHotspotOrLanIp()
        return if (detected != null) {
            detected.ip to "${detected.ip} (${detected.interfaceName})"
        } else {
            "" to "Enable Hotspot"
        }
    }

    fun queryCertSummary(secret: String, virtualIp: String): String {
        if (virtualIp.isBlank()) {
            return "Turn on Pixel Wi-Fi Hotspot to detect host IP"
        }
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
