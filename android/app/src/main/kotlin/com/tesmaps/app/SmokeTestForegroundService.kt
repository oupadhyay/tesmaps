package com.tesmaps.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.audio.MicProbeManager
import com.tesmaps.audio.SyntheticAudioGenerator
import com.tesmaps.net.LocalWebServer
import com.tesmaps.net.TesmapsVpnService
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset
import com.tesmaps.net.WebSocketHub
import com.tesmaps.net.WebTransportBridge
import com.tesmaps.net.WireFormat
import com.tesmaps.telemetry.TelemetryRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 0 orchestrator Foreground Service (`connectedDevice|microphone`).
 *
 * Starts with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` and elevates to include
 * `FOREGROUND_SERVICE_TYPE_MICROPHONE` only while actively probing microphones (catching
 * `SecurityException` safely to log Android 15/16 FGS behavior).
 */
class SmokeTestForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wtBridge = WebTransportBridge()
    private val wtHandle = AtomicLong(0L)
    private val clientConnected = AtomicBoolean(false)
    private val serverRunning = AtomicBoolean(false)
    // The server that the current client connected through; it can differ from the selected mode during a switch.
    private val activeLink = ActiveLink { credits }
    private val lastDropIdrMs = AtomicLong(0L)
    /** Sequence number of the last frame accepted for the current client, or -1. */
    private val lastSentVideoSeq = AtomicInteger(-1)
    /** The send queue refused a frame and waits for a keyframe. */
    @Volatile
    private var sendQueueBroken = false
    private val wsCallback by lazy { LinkCallback(TransportMode.WEBSOCKET) }
    private val webSockets by lazy {
        WebSocketHub(
            callback = wsCallback,
            log = { Log.d(TAG, it) },
            videoCapacity = {
                if (Flag.LONG_QUEUE in TesmapsRuntime.tuning.value) WebSocketHub.LONG_VIDEO_QUEUE
                else WebSocketHub.SHORT_VIDEO_QUEUE
            },
            onVideoDelivered = wsCallback::onVideoDelivered,
        ) { WebSocketHub.authToken(activePairingCode) }
    }
    private val webServer by lazy {
        LocalWebServer(log = { Log.d(TAG, it) }, webSockets = webSockets) { path ->
            if (path == TransportMode.CONFIG_PATH) {
                TesmapsRuntime.store(this).getTransportMode().configJson(
                    pageBuild,
                    TesmapsRuntime.tuning.value.pageFlags,
                    session = serverSessionId.takeIf { it.isNotEmpty() },
                )
            } else {
                webAsset(path)
            }
        }
    }

    /** Version of the page in this app. */
    private val pageBuild by lazy { webAsset("index.html")?.let { TransportMode.pageBuild(it.decodeToString()) } }

    private fun webAsset(path: String): ByteArray? = runCatching { assets.open("web/$path").use { it.readBytes() } }.getOrNull()

    private lateinit var telemetry: TelemetryRecorder
    private lateinit var hfpScoManager: HfpScoAudioManager
    private lateinit var micProbeManager: MicProbeManager

    private val encoderLock = Any()

    @Volatile
    private var encoder: VideoSource? = null

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var activeVirtualIp: VirtualIpPreset = VirtualIpPreset.DEFAULT

    @Volatile
    private var activeTargetIp: String = VirtualIpPreset.DEFAULT.ip

    @Volatile
    private var activeUseVpn: Boolean = true

    @Volatile
    private var activeVideoPreset: VideoPreset = VideoPreset.DEFAULT

    /** Room for the picture on the car page. Null for plain 16:9. */
    @Volatile
    private var activeViewport: WireFormat.Viewport? = null

    /** Last devicePixelRatio reported by `client_hello` (fallback for older cached pages without `viewport.dpr`). */
    @Volatile
    private var lastClientDpr: Double? = null

    /** Unique per-start token exposed in `transport.json` so a browser stuck on TCP retries UDP on restart. */
    @Volatile
    private var serverSessionId: String = ""

    @Volatile
    private var activePairingCode: String = ""

    /** Chosen on the car page, which sends it with every connection. */
    @Volatile
    private var nightMode = true

    private lateinit var videoBoost: VideoBoost
    private val credits by lazy {
        VideoCredits({ Flag.FLOW in TesmapsRuntime.tuning.value }, telemetry.counters.videoDelivery)
    }
    @Volatile
    private var heatRule = HeatRule()
    private val thermalGovernor = ThermalGovernor(
        initialPreset = VideoPreset.DEFAULT,
        clockMs = SystemClock::elapsedRealtime,
    )

    /** Android's thermal status: 0 is cool, 1 light and 2 moderate throttling. */
    @Volatile
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatus = status
        telemetry.counters.thermalStatus.set(status.toLong())
        telemetry.recordEvent("thermal_status", status.toString())
        sendControlMessage(WireFormat.ControlMessage.PhoneStatus(status))
        evaluateThermalGovernor()
    }

    private val carWaitJob = AtomicReference<Job?>(null)
    private var heatJob: Job? = null
    private var thermalTickJob: Job? = null
    private var webAudioJob: Job? = null
    private var hfpJob: Job? = null
    private var micJob: Job? = null
    private var isInForeground: Boolean = false

    private inner class LinkCallback(private val link: TransportMode) :
        LinkListener(link, activeLink, log = { Log.i(TAG, it) }) {
        override fun onCarConnected(remoteAddr: String) {
            lastSentVideoSeq.set(-1)
            sendQueueBroken = false
            clientConnected.set(true)
            carWaitJob.getAndSet(null)?.cancel()
            telemetry.counters.clientConnected.set(1L)
            telemetry.counters.link.set(link.linkName)
            telemetry.counters.videoInFlight.set(0L)
            telemetry.recordEvent("client_connected", link.linkName)

            TesmapsRuntime.updateState {
                it.copy(
                    clientStage = StageHealth.OK,
                    carLink = CarLink.CONNECTED,
                    connectedOver = link,
                    statusDetail = "Client connected over ${link.label}: $remoteAddr",
                )
            }
            updateNotification("On the car screen")

            // Send initial hello + active video/audio config and trigger immediate IDR
            sendControlMessage(
                WireFormat.ControlMessage.Hello(
                    role = "server",
                    version = "phase0-1",
                    extra = buildJsonObject {
                        put("virtualIp", activeTargetIp)
                        put("useVpn", activeUseVpn)
                        put("width", activeVideoPreset.width)
                        put("height", activeVideoPreset.height)
                        put("fps", activeVideoPreset.fps)
                    },
                )
            )
            sendControlMessage(
                WireFormat.ControlMessage.Config(
                    width = activeVideoPreset.width,
                    height = activeVideoPreset.height,
                    fps = activeVideoPreset.fps,
                    audioMode = "hfp",
                    virtualIp = activeTargetIp,
                    hfpPaddingMs = hfpScoManager.state.value.leadingSilenceMs,
                )
            )
            sendControlMessage(WireFormat.ControlMessage.PhoneStatus(thermalStatus))
            videoBoost.onNewLink()
            encoder?.requestIdr()
            startStreamForCar()
        }

        override fun onCarGone(reason: String) {
            clientConnected.set(false)
            telemetry.counters.clientConnected.set(0L)
            telemetry.counters.link.set(null)
            telemetry.counters.videoInFlight.set(0L)
            telemetry.recordEvent("client_disconnected", "${link.linkName} $reason")

            TesmapsRuntime.updateState {
                it.copy(
                    clientStage = if (serverRunning.get()) StageHealth.PENDING else StageHealth.OFF,
                    carLink = if (serverRunning.get()) CarLink.RECONNECTING else CarLink.NONE,
                    connectedOver = null,
                    statusDetail = "Client disconnected: $reason",
                )
            }
            if (serverRunning.get()) {
                updateNotification("Waiting for the car")
                waitForCar(hadCar = true)
            }
        }

        override fun onDeliveryUpdated() {
            telemetry.counters.videoInFlight.set(credits.inFlight.toLong())
        }

        override fun onControlMessage(jsonUtf8: ByteArray) {
            telemetry.counters.controlMessagesReceived.incrementAndGet()
            val msg = try {
                WireFormat.decodeControlMessage(jsonUtf8)
            } catch (t: Throwable) {
                Log.w(TAG, "Malformed control JSON: ${t.message}")
                telemetry.recordEvent("control_parse_error", t.message)
                return
            }

            when (msg) {
                is WireFormat.ControlMessage.Ping -> {
                    val stalled = activeLink.onCarAlive(link)
                    telemetry.counters.videoInFlight.set(credits.inFlight.toLong())
                    if (stalled && Flag.FLOW in TesmapsRuntime.tuning.value) {
                        telemetry.counters.flowStalls.incrementAndGet()
                        telemetry.recordEvent("flow_control", "stalled: no delivery report for ${VideoCredits.STALL_MS} ms")
                    }
                    sendControlMessage(
                        WireFormat.ControlMessage.Pong(
                            ts = msg.ts,
                            serverTs = System.currentTimeMillis(),
                            seq = msg.seq,
                            videoSeq = lastSentVideoSeq.get().takeIf { it >= 0 },
                        )
                    )
                }
                is WireFormat.ControlMessage.IdrRequest -> {
                    telemetry.counters.idrRequestsReceived.incrementAndGet()
                    telemetry.recordEvent("idr_request", msg.reason)
                    encoder?.requestIdr()
                }
                is WireFormat.ControlMessage.Telemetry -> {
                    telemetry.updateBrowserTelemetry(msg.payload, msg.rttMs)
                }
                is WireFormat.ControlMessage.SmokeCmd -> {
                    handleRemoteSmokeCmd(msg)
                }
                is WireFormat.ControlMessage.Hello -> {
                    telemetry.recordEvent("client_hello", "${msg.role}/${msg.version}", msg.extra)
                    val open = (msg.extra["pageBuild"] as? JsonPrimitive)?.contentOrNull
                    telemetry.recordEvent("page_build", if (open == pageBuild) "current" else "old: ${open ?: "no version"}")
                    val dpr = (msg.extra["dpr"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 0.5..6.0 }
                    if (dpr != null) lastClientDpr = dpr
                }
                is WireFormat.ControlMessage.Config -> {
                    val resolvedViewport = msg.viewport?.let { vp ->
                        if (vp.dpr == null && lastClientDpr != null) vp.copy(dpr = lastClientDpr) else vp
                    }
                    val changes = listOfNotNull(
                        msg.videoPreset,
                        resolvedViewport?.let { vp ->
                            val dprTag = vp.dpr?.let { "@${"%.2f".format(Locale.US, it)}" } ?: ""
                            "viewport ${vp.width}x${vp.height}$dprTag"
                        },
                        msg.audioMode?.let { "sound $it" },
                        msg.nightMode?.let { "night $it" },
                    )
                    telemetry.recordEvent("client_config", changes.joinToString())
                    if (msg.videoPreset != null) {
                        val pagePreset = VideoPreset.fromId(msg.videoPreset)
                        val chosen = TesmapsRuntime.store(this@SmokeTestForegroundService).takeChosenVideoPreset()
                        if (chosen != null && chosen != pagePreset) {
                            telemetry.recordEvent("video_preset_from_phone", chosen.id)
                            sendControlMessage(
                                WireFormat.ControlMessage.Config(width = null, height = null, fps = null, videoPreset = chosen.id)
                            )
                        }
                        // A page from before this setting sends no shape and shows only 16:9.
                        // Route through reconcileClientConfigAsync so a stale KEY_VIDEO_PRESET_CHOSEN
                        // never bumps an actively thermal-throttled phone back up or triggers a 180s lockout.
                        reconcileClientConfigAsync(chosen ?: pagePreset, resolvedViewport)
                    } else if (msg.width != null || msg.height != null) {
                        val nextPreset = VideoPreset.fromDimensions(msg.width, msg.height, msg.fps)
                        reconcileClientConfigAsync(nextPreset, null, keepViewport = true)
                    }
                    msg.hfpPaddingMs?.let { updateHfpPadding(it) }
                    msg.nightMode?.let {
                        nightMode = it
                        encoder?.setNightMode(it)
                    }
                }
                is WireFormat.ControlMessage.Pong,
                is WireFormat.ControlMessage.PhoneStatus,
                is WireFormat.ControlMessage.SmokeEvent,
                is WireFormat.ControlMessage.Unknown -> {
                    telemetry.recordEvent("control_rx", msg.javaClass.simpleName)
                }
            }
        }

        override fun onTouchEvent(touchBytes: ByteArray) {
            val event = try {
                WireFormat.decodeTouchEvent(touchBytes)
            } catch (t: Throwable) {
                Log.w(TAG, "Malformed touch payload: ${t.message}")
                return
            }
            telemetry.counters.touchEventsReceived.incrementAndGet()
            encoder?.onTouch(event)
        }

        override fun onServerError(message: String) {
            Log.e(TAG, "WebTransport native error: $message")
            telemetry.recordEvent("wt_error", message)
            TesmapsRuntime.updateState {
                it.copy(
                    wtStage = StageHealth.ERROR,
                    statusDetail = message,
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        TesmapsRuntime.ensureInitialized(this)
        telemetry = TesmapsRuntime.telemetry(this)
        hfpScoManager = HfpScoAudioManager(this)
        micProbeManager = MicProbeManager(this)
        videoBoost = VideoBoost(this) { telemetry.recordEvent("performance_hint", it) }
        createNotificationChannel()
        observeSubsystems()
        getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, thermalListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                promoteForegroundForVoice("Starting")
                val store = TesmapsRuntime.store(this)
                activePairingCode = intent.getStringExtra(EXTRA_PAIRING_CODE)
                    ?: store.getOrCreatePairingCode()
                activeVirtualIp = VirtualIpPreset.fromIp(
                    intent.getStringExtra(EXTRA_VIRTUAL_IP) ?: store.getVirtualIpPreset().ip
                )
                activeUseVpn = intent.getBooleanExtra(EXTRA_USE_VPN, activeVirtualIp.requiresVpn)
                activeTargetIp = intent.getStringExtra(EXTRA_TARGET_IP)
                    ?.takeIf { it.isNotBlank() }
                    ?: TesmapsRuntime.resolveHostForPreset(activeVirtualIp).first
                        .ifBlank { VirtualIpPreset.DEFAULT.ip }
                activeVideoPreset = VideoPreset.fromId(
                    intent.getStringExtra(EXTRA_VIDEO_PRESET) ?: store.getVideoPreset().id
                )
                activeViewport = store.getViewport()
                val padMs = intent.getIntExtra(EXTRA_HFP_PADDING_MS, store.getHfpPaddingMs())
                hfpScoManager.setLeadingSilenceMs(padMs)
                startSmokeServer()
            }
            ACTION_STOP -> {
                stopSmokeServer()
                stopSelf()
            }
            ACTION_UPDATE_VIDEO_PRESET -> {
                val preset = VideoPreset.fromId(intent.getStringExtra(EXTRA_VIDEO_PRESET))
                // If already connected, switchVideoPresetAsync pushes the new preset straight to the car,
                // so clear KEY_VIDEO_PRESET_CHOSEN to avoid stale reconnect overrides after later thermal steps.
                if (clientConnected.get()) {
                    TesmapsRuntime.store(this).takeChosenVideoPreset()
                }
                switchVideoPresetAsync(preset)
            }
            ACTION_UPDATE_HFP_PADDING -> {
                val padMs = intent.getIntExtra(
                    EXTRA_HFP_PADDING_MS,
                    HfpScoAudioManager.DEFAULT_PADDING_MS,
                )
                updateHfpPadding(padMs)
            }
            ACTION_UPDATE_TRANSPORT -> switchTransport()
            ACTION_UPDATE_VIDEO_SOURCE -> {
                if (serverRunning.get()) promoteForegroundForVoice(readyStatusText())
                switchVideoSource()
            }
            ACTION_FORCE_IDR -> {
                encoder?.requestIdr()
                telemetry.recordEvent("manual_idr", "Triggered from Android UI")
                TesmapsRuntime.updateState { it.copy(lastSmokeResult = "Forced IDR keyframe") }
            }
            ACTION_TEST_WEBAUDIO -> runWebAudioTest()
            ACTION_TEST_HFP_SCO -> {
                if (!isInForeground) {
                    promoteForeground(includeMicrophone = false, statusText = "Running BT HFP SCO test...")
                }
                runHfpScoTest()
            }
            ACTION_TEST_MIC_SCO -> {
                if (!isInForeground) {
                    promoteForeground(includeMicrophone = false, statusText = "Running SCO mic probe...")
                }
                runMicProbe(MicProbeManager.MicMode.BT_HFP_SCO)
            }
            ACTION_TEST_MIC_PIXEL -> {
                if (!isInForeground) {
                    promoteForeground(includeMicrophone = false, statusText = "Running Pixel mic probe...")
                }
                runMicProbe(MicProbeManager.MicMode.PIXEL_BUILTIN)
            }
            ACTION_STOP_MIC -> micProbeManager.stopProbe()
        }
        return if (serverRunning.get()) START_STICKY else START_NOT_STICKY
    }

    private fun startSmokeServer() {
        if (!serverRunning.compareAndSet(false, true)) return
        serverSessionId = UUID.randomUUID().toString().substring(0, 8)

        telemetry.counters.resetSessionCounters()
        telemetry.counters.videoWidth.set(activeVideoPreset.width.toLong())
        telemetry.counters.videoHeight.set(activeVideoPreset.height.toLong())
        telemetry.counters.videoTargetFps.set(activeVideoPreset.fps.toLong())
        telemetry.counters.thermalStatus.set(thermalStatus.toLong())
        val initialTuning = TesmapsRuntime.tuning.value
        telemetry.counters.flowControl.set(if (Flag.FLOW in initialTuning) 1L else 0L)
        telemetry.start()
        telemetry.recordEvent("tuning", initialTuning.toString())
        heatRule = HeatRule()
        applyMaxFps(initialTuning)
        heatJob?.cancel()
        heatJob = serviceScope.launch { watchHeat() }
        synchronized(encoderLock) {
            thermalGovernor.reset(activeVideoPreset)
        }
        thermalTickJob?.cancel()
        thermalTickJob = serviceScope.launch {
            while (isActive && serverRunning.get()) {
                delay(THERMAL_TICK_INTERVAL_MS)
                evaluateThermalGovernor()
            }
        }

        // Without it the locked phone may not answer the car.
        acquireWakeLock()

        TesmapsRuntime.updateState {
            it.copy(
                isServerRunning = true,
                vpnStage = if (activeUseVpn) StageHealth.PENDING else StageHealth.OK,
                wtStage = StageHealth.PENDING,
                clientStage = StageHealth.PENDING,
                videoStage = StageHealth.PENDING,
                audioStage = StageHealth.OK,
                resolvedHostIp = activeTargetIp,
                carLink = CarLink.NONE,
                connectedOver = null,
                vpnBlock = null,
                stoppedWithoutCar = false,
                statusDetail = if (activeUseVpn) {
                    "Bringing up local VPN ($activeTargetIp)..."
                } else {
                    "Starting Direct WebTransport on $activeTargetIp:$WT_PORT (No VPN)..."
                },
                certSummary = TesmapsRuntime.queryCertSummary(activePairingCode, activeTargetIp),
            )
        }

        // 1. Start local /32 VPN interface (skipped in Direct Hotspot No-VPN mode)
        if (activeUseVpn) {
            TesmapsVpnService.startVpn(this, activeTargetIp)
        }

        // 2. The video source and the Wi-Fi lock cost battery, so they wait for the car: startStreamForCar()
        waitForCar(hadCar = false)

        // 3. Start Rust WebTransport QUIC server bound to 0.0.0.0:4433 with cert SAN = activeTargetIp
        serviceScope.launch {
            if (activeUseVpn) {
                // Brief wait so TUN interface establishes before logging readiness
                var waited = 0
                while (!TesmapsVpnService.state.value.isRunning && waited < 15 && serverRunning.get()) {
                    delay(100L)
                    waited++
                }
            }
            if (!serverRunning.get()) return@launch

            // Bind QUIC UDP (:4433) BEFORE starting the HTTPS page server so `/transport.json` never advertises
            // `"transport":"wt"` before WebTransport is ready to accept handshakes.
            wtBridge.setOptions(TesmapsRuntime.tuning.value.toNetworkOptions())
            val handle = wtBridge.start(
                bindIp = WT_BIND_IP,
                port = WT_PORT,
                secret = activePairingCode,
                virtualIp = activeTargetIp,
                callback = LinkCallback(TransportMode.WEBTRANSPORT),
            )
            wtHandle.set(handle)
            startWebClientServer()
            if (handle != 0L) {
                telemetry.counters.wtServerActive.set(1L)
                val modeTag = if (activeUseVpn) "vpn" else "direct-no-vpn"
                telemetry.recordEvent("wt_started", modeTag)
                TesmapsRuntime.updateState {
                    it.copy(
                        wtStage = StageHealth.OK,
                        statusDetail = if (activeUseVpn) {
                            "Listening on $activeTargetIp:$WT_PORT (QUIC/WebTransport)"
                        } else {
                            "Direct (No VPN): connect Tesla to $activeTargetIp:$WT_PORT"
                        },
                    )
                }
                updateNotification(readyStatusText())
            } else {
                telemetry.counters.wtServerActive.set(0L)
                TesmapsRuntime.updateState {
                    it.copy(
                        wtStage = StageHealth.ERROR,
                        statusDetail = if (!WebTransportBridge.isNativeLoaded) {
                            "libtesmaps_wt.so is not in this build"
                        } else {
                            "Failed to start WebTransport server on :$WT_PORT"
                        },
                    )
                }
                updateNotification("UDP is not available")
            }
        }
    }

    /** Serves the web client over HTTPS when a certificate is installed; WebTransport works without it. */
    private fun startWebClientServer() {
        val url = try {
            val identity = TesmapsRuntime.webIdentity(this)
            if (identity == null) {
                telemetry.recordEvent("web_server", "no certificate installed")
                TesmapsRuntime.updateState { it.copy(lastSmokeResult = "No web certificate: phone page and wss are off") }
                return
            }
            check(!identity.isExpired()) { "certificate expired on ${identity.expiresAt}" }
            webServer.start(identity, activeTargetIp, TesmapsRuntime.WEB_PORT)
            TesmapsRuntime.webClientUrl(identity)
        } catch (t: Throwable) {
            Log.e(TAG, "Web client server failed", t)
            telemetry.recordEvent("web_server_error", t.message)
            TesmapsRuntime.updateState { it.copy(webStage = StageHealth.ERROR, lastSmokeResult = "Web page server failed: ${t.message}") }
            return
        }
        telemetry.recordEvent("web_server", "started")
        TesmapsRuntime.updateState { it.copy(webStage = StageHealth.OK, targetUrl = url) }
    }

    private fun stopSmokeServer() {
        serverRunning.set(false)
        clientConnected.set(false)
        carWaitJob.getAndSet(null)?.cancel()
        heatJob?.cancel()
        heatJob = null
        thermalTickJob?.cancel()
        thermalTickJob = null
        webServer.stop()
        activeLink.clear()

        webAudioJob?.cancel()
        hfpJob?.cancel()
        micJob?.cancel()
        micProbeManager.stopProbe()
        hfpScoManager.stopAndRelease()

        stopVideoEncoder()
        credits.onLinkChanged()
        telemetry.counters.videoInFlight.set(0L)

        val handle = wtHandle.getAndSet(0L)
        if (handle != 0L) {
            wtBridge.stop(handle)
        }
        telemetry.counters.wtServerActive.set(0L)
        telemetry.counters.clientConnected.set(0L)
        telemetry.counters.vpnActive.set(0L)

        if (activeUseVpn || TesmapsVpnService.state.value.isRunning) {
            TesmapsVpnService.stopVpn(this)
        }
        releaseWakeLock()
        telemetry.stop()

        val persistedPreset = TesmapsRuntime.store(this).getVideoPreset()
        TesmapsRuntime.updateState {
            it.copy(
                isServerRunning = false,
                videoPreset = persistedPreset,
                vpnStage = StageHealth.OFF,
                wtStage = StageHealth.OFF,
                webStage = StageHealth.OFF,
                clientStage = StageHealth.OFF,
                videoStage = StageHealth.OFF,
                audioStage = StageHealth.OFF,
                carLink = CarLink.NONE,
                connectedOver = null,
                isWebAudioTestRunning = false,
                isHfpTestRunning = false,
                activeMicModeLabel = null,
                statusDetail = "Stopped",
            )
        }
        if (isInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
        }
    }

    private fun waitForCar(hadCar: Boolean) {
        val job = serviceScope.launch {
            CarWait.run(
                hadCar = hadCar,
                onLost = {
                    TesmapsRuntime.updateState {
                        if (it.carLink == CarLink.RECONNECTING) it.copy(carLink = CarLink.LOST) else it
                    }
                },
                onReleaseStream = ::releaseStream,
                onStop = { mainExecutor.execute(::stopWithoutCar) },
            )
        }
        carWaitJob.getAndSet(job)?.cancel()
    }

    private fun stopWithoutCar() {
        if (clientConnected.get() || !serverRunning.get()) return
        telemetry.recordEvent("stopped_without_car", "${CarWait.STOP_AFTER_MS / 60_000} min")
        TesmapsRuntime.updateState { it.copy(stoppedWithoutCar = true) }
        stopSmokeServer()
        stopSelf()
    }

    /** Runs apart from the caller, which is the thread that reads the car's messages. */
    private fun startStreamForCar() {
        serviceScope.launch {
            synchronized(encoderLock) {
                if (!serverRunning.get() || !clientConnected.get()) return@launch
                acquireWifiLock()
                if (encoder == null) startVideoEncoderLocked(activeVideoPreset)
            }
        }
    }

    private fun releaseStream() {
        synchronized(encoderLock) {
            if (clientConnected.get()) return
            stopVideoEncoderLocked()
            releaseWifiLock()
        }
        telemetry.recordEvent("stream_released", "no car")
        TesmapsRuntime.updateState { it.copy(videoStage = StageHealth.PENDING) }
    }

    /** False while waiting for the car: a new setting is then only stored. */
    private fun streamWanted() = serverRunning.get() && (clientConnected.get() || encoder != null)

    private fun startVideoEncoderLocked(preset: VideoPreset) {
        stopVideoEncoderLocked()
        val kind = TesmapsRuntime.store(this).getVideoSource()
        val view = activeViewport ?: WireFormat.Viewport.WIDE
        val nativeFit = Flag.NATIVE_FIT in TesmapsRuntime.tuning.value
        val config = AapVideoConfig.fit(
            lines = preset.height,
            fps = preset.fps,
            viewWidth = view.width,
            viewHeight = view.height,
            capWidth = if (nativeFit) view.physicalWidth else null,
            capHeight = if (nativeFit) view.physicalHeight else null,
        )
        val ownShape = kind == VideoSourceKind.ANDROID_AUTO
        telemetry.counters.videoWidth.set((if (ownShape) config.width else preset.width).toLong())
        telemetry.counters.videoHeight.set((if (ownShape) config.height else preset.height).toLong())
        telemetry.counters.videoTargetFps.set(preset.fps.toLong())
        if (ownShape) telemetry.recordEvent("picture_shape", "${config.width}x${config.height} in ${config.resolution.name}, ${config.density} dpi")

        TesmapsRuntime.updateState { it.copy(videoPreset = preset, videoSource = kind, videoStage = StageHealth.PENDING) }
        val source = when (kind) {
            VideoSourceKind.TEST_PATTERN -> SyntheticH264Encoder(
                preset = preset,
                onEncodedWireFrame = { frame, isKeyframe ->
                    onEncodedFrameSlice(frame, 0, frame.size, isKeyframe, SYNTHETIC_PRODUCER)
                },
                onError = { msg ->
                    telemetry.recordEvent("encoder_error", msg)
                    TesmapsRuntime.updateState { it.copy(videoStage = StageHealth.ERROR, statusDetail = msg) }
                },
            )
            VideoSourceKind.ANDROID_AUTO -> AndroidAutoSource(
                identityDir = TesmapsRuntime.headUnitIdentityDir(this),
                config = config,
                microphone = PhoneMicrophone(this) { event, detail -> telemetry.recordEvent(event, detail) },
                onStatus = { msg, health ->
                    telemetry.recordEvent("android_auto", msg)
                    TesmapsRuntime.updateState { it.copy(videoStage = health, statusDetail = msg) }
                },
                onTouchSent = telemetry.counters.touchDelays::add,
                night = nightMode,
                tuning = { TesmapsRuntime.tuning.value },
                onEncodedWireFrameSlice = ::onEncodedFrameSlice,
            )
        }
        encoder = source
        source.setMaxFps(TesmapsRuntime.tuning.value.maxFps(heatRule.fps))
        if (!source.start()) {
            encoder = null
        } else if (kind == VideoSourceKind.TEST_PATTERN) {
            TesmapsRuntime.updateState { it.copy(videoStage = StageHealth.OK) }
        }
    }

    /** Reads thermal headroom while a car is connected, logs [HeatRule], and enforces only when `heatCap` is on. */
    private suspend fun watchHeat() {
        val power = getSystemService(PowerManager::class.java)
        while (serverRunning.get()) {
            if (clientConnected.get()) {
                val headroom = runCatching { power.getThermalHeadroom(0) }.getOrDefault(Float.NaN)
                telemetry.counters.thermalHeadroom.set(headroom)
                val rule = heatRule
                val before = rule.fps
                val asked = rule.update(SystemClock.elapsedRealtime(), thermalStatus, headroom)
                telemetry.counters.heatRuleFps.set(asked.toLong())
                if (asked != before) {
                    val used = if (TesmapsRuntime.tuning.value.heatCap) "used" else "only watched"
                    telemetry.recordEvent("heat_rule", "$asked fps at level $thermalStatus, headroom $headroom, $used")
                    applyMaxFps(TesmapsRuntime.tuning.value)
                }
            }
            delay(HeatRule.INTERVAL_MS)
        }
    }

    private fun applyMaxFps(tuning: Tuning) {
        val fps = tuning.maxFps(heatRule.fps)
        telemetry.counters.maxFps.set(fps.toLong())
        encoder?.setMaxFps(fps)
    }

    private fun onEncodedFrameSlice(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        isKeyframe: Boolean,
        producer: VideoProducer,
    ) {
        telemetry.counters.videoFramesEncoded.incrementAndGet()
        if (!clientConnected.get()) {
            producer.onVideoDelivered(1)
            return
        }
        telemetry.counters.frameGaps.mark()
        videoBoost.onFrame(TesmapsRuntime.tuning.value.performanceHint, thermalStatus)
        if (activeLink.send(producer) { link -> sendVideoSlice(link, buffer, offset, length, isKeyframe) }) {
            lastSentVideoSeq.set(WireFormat.videoSeq(buffer, offset))
            sendQueueBroken = false
            telemetry.counters.videoInFlight.set(credits.inFlight.toLong())
            telemetry.counters.videoFramesSent.incrementAndGet()
            telemetry.counters.videoBytesSent.addAndGet(length.toLong())
            if (isKeyframe) telemetry.counters.videoKeyframesSent.incrementAndGet()
        } else {
            telemetry.counters.videoFramesDropped.incrementAndGet()
            // One refused frame makes the ones after it useless until the next keyframe.
            val reason = if (sendQueueBroken) telemetry.counters.videoDropsUntilKeyframe else telemetry.counters.videoDropsQueueFull
            reason.incrementAndGet()
            sendQueueBroken = true
            requestIdrAfterDrop()
        }
    }

    /** Also restarts Android Auto after the user closed it. */
    private fun switchVideoSource() {
        serviceScope.launch {
            synchronized(encoderLock) {
                if (streamWanted()) startVideoEncoderLocked(activeVideoPreset)
            }
        }
    }

    private fun sendVideoSlice(
        link: TransportMode,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        isKeyframe: Boolean,
    ): Boolean = when (link) {
        TransportMode.WEBSOCKET -> webSockets.sendVideoSlice(buffer, offset, length, isKeyframe)
        TransportMode.WEBTRANSPORT -> wtBridge.sendVideoSlice(wtHandle.get(), buffer, offset, length, isKeyframe)
    }

    private fun sendAudio(frame: ByteArray): Boolean = when (activeLink.mode) {
        TransportMode.WEBSOCKET -> webSockets.sendAudio(frame)
        TransportMode.WEBTRANSPORT -> wtBridge.sendAudio(wtHandle.get(), frame)
        null -> false
    }

    /** A full send queue refuses frames until the next keyframe, so ask for one, at most twice a second. */
    private fun requestIdrAfterDrop() {
        val now = SystemClock.elapsedRealtime()
        val last = lastDropIdrMs.get()
        if (now - last >= DROP_IDR_INTERVAL_MS && lastDropIdrMs.compareAndSet(last, now)) {
            telemetry.counters.videoRestarts.incrementAndGet()
            encoder?.requestIdr()
        }
    }

    /** Tells a connected client to reconnect. A client that lost its link reads the new mode on its next retry. */
    private fun switchTransport() {
        val mode = TesmapsRuntime.store(this).getTransportMode()
        telemetry.recordEvent("transport_selected", mode.id)
        if (activeLink.mode != mode) {
            sendControlMessage(
                WireFormat.ControlMessage.Config(width = null, height = null, fps = null, transport = mode.id)
            )
        }
    }

    private fun stopVideoEncoder() {
        synchronized(encoderLock) {
            stopVideoEncoderLocked()
            releaseWifiLock()
        }
    }

    private fun stopVideoEncoderLocked() {
        val current = encoder
        encoder = null
        current?.stop()
        videoBoost.stop()
    }

    /** Evaluates thermal status and applies any preset transition atomically under [encoderLock] when [Flag.THERMAL_GOV] is on. */
    private fun evaluateThermalGovernor() {
        if (!isThermalGovernorActive(TesmapsRuntime.tuning.value)) return
        if (!streamWanted()) return
        serviceScope.launch {
            synchronized(encoderLock) {
                if (!isThermalGovernorActive(TesmapsRuntime.tuning.value) || !streamWanted()) return@synchronized
                val decision = thermalGovernor.evaluate(thermalStatus) ?: return@synchronized
                telemetry.recordEvent(
                    "thermal_governor",
                    "${decision.kind.name.lowercase(Locale.ROOT)} ${decision.from.id}->${decision.to.id} (${decision.reason})",
                )
                applyPictureSwitchLocked(
                    preset = decision.to,
                    viewport = activeViewport,
                    persistPreset = false,
                    sendPresetToClient = false,
                )
            }
        }
    }

    /** Resets governor timers on enable, or restores the user's target preset if turned off while stepped down. */
    private fun onThermalGovernorFlagChanged(enabled: Boolean) {
        serviceScope.launch {
            synchronized(encoderLock) {
                val restorePreset = resolveThermalGovernorToggle(thermalGovernor, enabled, activeVideoPreset)
                if (restorePreset != null) {
                    telemetry.recordEvent("thermal_governor", "disabled restoring ${activeVideoPreset.id}->${restorePreset.id}")
                    applyPictureSwitchLocked(
                        preset = restorePreset,
                        viewport = activeViewport,
                        persistPreset = false,
                        sendPresetToClient = false,
                    )
                }
            }
        }
    }

    /**
     * Handles an automatic browser `client_config` (connect, reconnect, or resize) atomically under
     * [encoderLock] without bumping a thermally throttled stream back up or overwriting `localStorage`.
     */
    private fun reconcileClientConfigAsync(
        pagePreset: VideoPreset,
        viewport: WireFormat.Viewport?,
        keepViewport: Boolean = false,
    ) {
        serviceScope.launch {
            synchronized(encoderLock) {
                val effectivePreset = if (isThermalGovernorActive(TesmapsRuntime.tuning.value)) {
                    thermalGovernor.onClientConfig(pagePreset)
                } else {
                    thermalGovernor.reset(pagePreset)
                    pagePreset
                }
                // Always persist the user's preferred ceiling, never a transient thermal step-down.
                TesmapsRuntime.store(this@SmokeTestForegroundService).setVideoPreset(pagePreset)
                applyPictureSwitchLocked(
                    preset = effectivePreset,
                    viewport = if (keepViewport) activeViewport else viewport,
                    persistPreset = false,
                    sendPresetToClient = false,
                )
            }
        }
    }

    /**
     * Dispatches explicit user video preset changes onto [serviceScope] (never blocking the Rust JNI/Tokio
     * thread or the Android main thread) and avoids redundant MediaCodec teardown/restart
     * when the requested preset already matches the active running encoder.
     */
    private fun switchVideoPresetAsync(
        preset: VideoPreset,
        persist: Boolean = true,
        isUserAction: Boolean = true,
    ) = switchPictureAsync(preset, persist = persist, isUserAction = isUserAction) { activeViewport }

    private fun switchPictureAsync(
        preset: VideoPreset,
        viewport: WireFormat.Viewport?,
        persist: Boolean = true,
        isUserAction: Boolean = true,
    ) = switchPictureAsync(preset, persist = persist, isUserAction = isUserAction) { viewport }

    private fun switchPictureAsync(
        preset: VideoPreset,
        persist: Boolean = true,
        isUserAction: Boolean = true,
        viewport: () -> WireFormat.Viewport?,
    ) {
        serviceScope.launch {
            synchronized(encoderLock) {
                if (isUserAction) {
                    thermalGovernor.onUserPresetSelected(preset)
                }
                applyPictureSwitchLocked(
                    preset = preset,
                    viewport = viewport(),
                    persistPreset = persist,
                    sendPresetToClient = isUserAction,
                )
            }
        }
    }

    /** Must be called while holding [encoderLock]. */
    private fun applyPictureSwitchLocked(
        preset: VideoPreset,
        viewport: WireFormat.Viewport?,
        persistPreset: Boolean,
        sendPresetToClient: Boolean,
    ) {
        val sameShape = (viewport ?: WireFormat.Viewport.WIDE).isClose(activeViewport ?: WireFormat.Viewport.WIDE)
        if (!sameShape) {
            activeViewport = viewport
            TesmapsRuntime.store(this@SmokeTestForegroundService).setViewport(viewport)
        }
        val shapeCounts = TesmapsRuntime.store(this@SmokeTestForegroundService).getVideoSource() == VideoSourceKind.ANDROID_AUTO
        val alreadyRunningSamePreset = preset == activeVideoPreset && (sameShape || !shapeCounts) && encoder != null
        activeVideoPreset = preset
        if (persistPreset) {
            TesmapsRuntime.store(this@SmokeTestForegroundService).setVideoPreset(preset)
        }
        TesmapsRuntime.updateState { it.copy(videoPreset = preset) }
        if (!streamWanted()) return
        if (alreadyRunningSamePreset) {
            if (sendPresetToClient) {
                sendControlMessage(
                    WireFormat.ControlMessage.Config(
                        width = preset.width,
                        height = preset.height,
                        fps = preset.fps,
                        videoPreset = preset.id,
                    )
                )
            }
            encoder?.requestIdr()
            return
        }
        startVideoEncoderLocked(preset)
        sendControlMessage(
            WireFormat.ControlMessage.Config(
                width = preset.width,
                height = preset.height,
                fps = preset.fps,
                // Omit videoPreset on transient thermal steps so the browser does not clobber localStorage.
                videoPreset = if (sendPresetToClient) preset.id else null,
            )
        )
        telemetry.recordEvent("video_preset_changed", preset.label)
    }

    private fun updateHfpPadding(paddingMs: Int) {
        hfpScoManager.setLeadingSilenceMs(paddingMs)
        TesmapsRuntime.store(this).setHfpPaddingMs(paddingMs)
        TesmapsRuntime.updateState { it.copy(hfpPaddingMs = hfpScoManager.state.value.leadingSilenceMs) }
    }

    private fun handleRemoteSmokeCmd(cmd: WireFormat.ControlMessage.SmokeCmd) {
        telemetry.recordEvent("smoke_cmd_rx", cmd.cmd, cmd.raw)
        when (cmd.cmd) {
            "webaudio_test" -> runWebAudioTest(cmd.durationMs ?: SyntheticAudioGenerator.DEFAULT_DURATION_MS)
            "hfp_test" -> {
                cmd.paddingMs?.let { updateHfpPadding(it) }
                runHfpScoTest(cmd.durationMs ?: SyntheticAudioGenerator.DEFAULT_DURATION_MS)
            }
            "mic_sco_test" -> runMicProbe(
                MicProbeManager.MicMode.BT_HFP_SCO,
                (cmd.durationMs ?: MicProbeManager.DEFAULT_PROBE_DURATION_MS.toInt()).toLong(),
            )
            "mic_phone_test" -> runMicProbe(
                MicProbeManager.MicMode.PIXEL_BUILTIN,
                (cmd.durationMs ?: MicProbeManager.DEFAULT_PROBE_DURATION_MS.toInt()).toLong(),
            )
            "set_video" -> {
                TesmapsRuntime.store(this).takeChosenVideoPreset() // The page's choice is newer.
                val preset = VideoPreset.fromDimensions(cmd.width, cmd.height, cmd.fps)
                switchVideoPresetAsync(preset)
            }
            "idr" -> encoder?.requestIdr()
            else -> {
                sendSmokeEvent("unknown_cmd", "ignored", "Unsupported smoke_cmd: ${cmd.cmd}")
            }
        }
    }

    /**
     * Phase 0 Test 3a: Streams a 3-second 48 kHz stereo synthetic PCM clip over WebTransport (`0x02`).
     */
    private fun runWebAudioTest(durationMs: Int = SyntheticAudioGenerator.DEFAULT_DURATION_MS) {
        if (webAudioJob?.isActive == true) return
        webAudioJob = serviceScope.launch {
            if (!clientConnected.get()) {
                val msg = "Test 3a skipped: no Tesla client connected"
                TesmapsRuntime.updateState { it.copy(lastSmokeResult = msg) }
                telemetry.recordEvent("webaudio_test", msg)
                return@launch
            }

            TesmapsRuntime.updateState {
                it.copy(
                    isWebAudioTestRunning = true,
                    lastSmokeResult = "Streaming Test 3a (48kHz stereo WebAudio)...",
                )
            }
            sendSmokeEvent("webaudio_test", "started", "48kHz stereo ${durationMs}ms")

            try {
                val samples = SyntheticAudioGenerator.generateWebAudioClip48kStereo(durationMs)
                val samplesPerChunk = 960 * 2 // 20 ms stereo @ 48 kHz
                var offset = 0
                var chunksSent = 0
                val startNs = System.nanoTime()

                while (offset < samples.size && isActive && clientConnected.get()) {
                    val count = minOf(samplesPerChunk, samples.size - offset)
                    val isLast = (offset + count) >= samples.size
                    val flags = WireFormat.FLAG_AUDIO_STEREO or
                        if (isLast) WireFormat.FLAG_AUDIO_END else 0
                    val tsUs = ((offset / 2).toLong() * 1_000_000L) / SyntheticAudioGenerator.SAMPLE_RATE_WEBAUDIO
                    val frame = WireFormat.encodeAudioFrameFromShorts(
                        streamId = WireFormat.AUDIO_STREAM_MEDIA,
                        flags = flags,
                        sampleRate = SyntheticAudioGenerator.SAMPLE_RATE_WEBAUDIO,
                        timestampUs = tsUs,
                        samples = samples,
                        sampleOffset = offset,
                        sampleCount = count,
                    )
                    if (sendAudio(frame)) {
                        telemetry.counters.audioFramesSent.incrementAndGet()
                        telemetry.counters.audioBytesSent.addAndGet(frame.size.toLong())
                        chunksSent++
                    }
                    offset += count
                    val targetElapsedMs = chunksSent * 20L
                    val actualElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val sleepMs = targetElapsedMs - actualElapsedMs
                    if (sleepMs > 1L) delay(sleepMs)
                }

                val summary = "Test 3a complete ($chunksSent chunks @ 48kHz stereo)"
                telemetry.recordEvent("webaudio_test", summary)
                sendSmokeEvent(
                    event = "webaudio_test",
                    status = "ok",
                    detail = summary,
                    metrics = buildJsonObject {
                        put("chunksSent", chunksSent)
                        put("sampleRate", SyntheticAudioGenerator.SAMPLE_RATE_WEBAUDIO)
                        put("durationMs", durationMs)
                    },
                )
                TesmapsRuntime.updateState {
                    it.copy(isWebAudioTestRunning = false, lastSmokeResult = summary)
                }
            } catch (t: Throwable) {
                val err = "Test 3a error: ${t.message}"
                telemetry.recordEvent("webaudio_test_error", err)
                sendSmokeEvent("webaudio_test", "error", err)
                TesmapsRuntime.updateState {
                    it.copy(isWebAudioTestRunning = false, lastSmokeResult = err)
                }
            }
        }
    }

    /**
     * Phase 0 Test 3b: Plays a 3-second 16 kHz mono clip over Bluetooth HFP SCO with
     * configured leading silence padding, measuring SCO bring-up latency and releasing cleanly.
     */
    private fun runHfpScoTest(durationMs: Int = SyntheticAudioGenerator.DEFAULT_DURATION_MS) {
        if (hfpJob?.isActive == true) return
        hfpJob = serviceScope.launch {
            val paddingMs = hfpScoManager.state.value.leadingSilenceMs
            TesmapsRuntime.updateState {
                it.copy(
                    isHfpTestRunning = true,
                    audioStage = StageHealth.PENDING,
                    lastSmokeResult = "Running Test 3b (BT HFP SCO, ${paddingMs}ms pad)...",
                )
            }
            telemetry.counters.scoActive.set(1L)
            sendSmokeEvent("hfp_test", "started", "paddingMs=$paddingMs")

            val result = hfpScoManager.playTestClip(paddingMs = paddingMs, durationMs = durationMs)
            telemetry.counters.scoActive.set(0L)
            if (result.scoSetupMs >= 0L) {
                telemetry.counters.lastScoSetupMs.set(result.scoSetupMs)
            }

            val summary = if (result.success) {
                "Test 3b OK: SCO ${result.scoSetupMs} ms (${result.deviceName ?: "BT SCO"}, pad ${result.leadingSilenceMs} ms)"
            } else {
                "Test 3b failed: ${result.error ?: "unknown"}"
            }
            val metrics = buildJsonObject {
                put("success", result.success)
                put("scoConnected", result.scoConnected)
                put("scoSetupMs", result.scoSetupMs)
                put("leadingSilenceMs", result.leadingSilenceMs)
                put("durationMs", result.durationMs)
                result.deviceName?.let { put("deviceName", it) }
            }
            // Without the summary, because it names the Bluetooth device.
            telemetry.recordEvent("hfp_test", result.error, metrics)
            sendSmokeEvent(
                event = "hfp_test",
                status = if (result.success) "ok" else "error",
                detail = summary,
                metrics = metrics,
                scoSetupMs = if (result.scoSetupMs >= 0L) result.scoSetupMs else null,
                error = result.error,
            )

            TesmapsRuntime.updateState {
                it.copy(
                    isHfpTestRunning = false,
                    audioStage = if (result.success) StageHealth.OK else StageHealth.ERROR,
                    lastSmokeResult = summary,
                )
            }
            if (!serverRunning.get()) {
                stopForegroundIfIdle()
            }
        }
    }

    /**
     * Probes either BT HFP SCO cabin mic or Pixel built-in mic, safely promoting FGS type to
     * include `microphone` while active and capturing any Android 15/16 `SecurityException`.
     */
    private fun runMicProbe(
        mode: MicProbeManager.MicMode,
        durationMs: Long = MicProbeManager.DEFAULT_PROBE_DURATION_MS,
    ) {
        if (micJob?.isActive == true) {
            micProbeManager.stopProbe()
            return
        }
        micJob = serviceScope.launch {
            var fgsElevationError: String? = null
            try {
                promoteForeground(includeMicrophone = true, statusText = "Mic probe (${mode.displayName})...")
            } catch (se: SecurityException) {
                fgsElevationError = "FGS microphone SecurityException: ${se.message}"
                Log.w(TAG, fgsElevationError, se)
                telemetry.recordEvent("fgs_mic_security_exception", fgsElevationError)
            } catch (t: Throwable) {
                fgsElevationError = "FGS microphone elevation error: ${t.message}"
                Log.w(TAG, fgsElevationError, t)
            }

            TesmapsRuntime.updateState {
                it.copy(
                    activeMicModeLabel = mode.displayName,
                    lastSmokeResult = "Probing ${mode.displayName} (${durationMs / 1000}s)...",
                )
            }
            sendSmokeEvent(mode.wireName, "started", fgsElevationError ?: mode.displayName)

            val result = micProbeManager.runProbe(
                mode = mode,
                durationMs = durationMs,
                onLiveLevel = { rmsDb, _ -> telemetry.counters.setMicRmsDbfs(rmsDb) },
            )

            if (result.startupLatencyMs >= 0L) {
                telemetry.counters.lastMicStartupMs.set(result.startupLatencyMs)
            }
            telemetry.counters.setMicRmsDbfs(result.avgRmsDbfs)

            val summary = if (result.success) {
                String.format(
                    Locale.US,
                    "%s OK: RMS %.1f dBFS, peak %.1f dBFS, start %d ms [%s]",
                    mode.displayName,
                    result.avgRmsDbfs,
                    result.maxPeakDbfs,
                    result.startupLatencyMs,
                    result.routedDeviceName ?: "default",
                )
            } else {
                val secTag = if (result.securityExceptionCaptured) "[SecurityException] " else ""
                "$secTag${mode.displayName} failed: ${result.error ?: fgsElevationError ?: "unknown"}"
            }

            val metrics = buildJsonObject {
                put("mode", mode.wireName)
                put("success", result.success)
                put("startupLatencyMs", result.startupLatencyMs)
                put("avgRmsDbfs", result.avgRmsDbfs)
                put("maxPeakDbfs", result.maxPeakDbfs)
                put("buffersRead", result.buffersRead)
                put("securityExceptionCaptured", result.securityExceptionCaptured)
                result.routedDeviceName?.let { put("routedDevice", it) }
                fgsElevationError?.let { put("fgsElevationError", it) }
            }
            telemetry.recordEvent(mode.wireName, result.error, metrics)
            sendSmokeEvent(
                event = mode.wireName,
                status = if (result.success) "ok" else "error",
                detail = summary,
                metrics = metrics,
                rmsDb = result.avgRmsDbfs,
                peakDb = result.maxPeakDbfs,
                micStartupMs = if (result.startupLatencyMs >= 0L) result.startupLatencyMs else null,
                error = result.error ?: fgsElevationError,
            )

            TesmapsRuntime.updateState {
                it.copy(
                    activeMicModeLabel = null,
                    lastSmokeResult = summary,
                )
            }

            if (serverRunning.get()) {
                // Drop back to connectedDevice-only FGS once mic probe ends, unless Android Auto needs the microphone
                promoteForegroundForVoice(readyStatusText())
            } else {
                stopForegroundIfIdle()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeSubsystems() {
        serviceScope.launch {
            TesmapsVpnService.state.collectLatest { vpn ->
                telemetry.counters.vpnActive.set(if (vpn.isRunning) 1L else 0L)
                if (serverRunning.get() && !activeUseVpn) return@collectLatest
                TesmapsRuntime.updateState { current ->
                    val vpnHealth = when {
                        vpn.isRunning -> StageHealth.OK
                        vpn.lastError != null -> StageHealth.ERROR
                        current.isServerRunning -> StageHealth.PENDING
                        else -> StageHealth.OFF
                    }
                    current.copy(
                        vpnStage = vpnHealth,
                        statusDetail = vpn.lastError ?: current.statusDetail,
                    )
                }
            }
        }

        serviceScope.launch {
            var prevAapFlags = aapSessionInitFlags(TesmapsRuntime.tuning.value)
            var prevThermalGov = isThermalGovernorActive(TesmapsRuntime.tuning.value)
            TesmapsRuntime.tuning.collect { tuning ->
                telemetry.counters.flowControl.set(if (Flag.FLOW in tuning) 1L else 0L)
                wtBridge.setOptions(tuning.toNetworkOptions())
                applyMaxFps(tuning)

                val nextAapFlags = aapSessionInitFlags(tuning)
                // Android Auto negotiates window, flow-control ACK mode, and TLS cipher at session init.
                // Flag.QUICK_ACK takes effect immediately with zero restart.
                if (nextAapFlags != prevAapFlags) {
                    prevAapFlags = nextAapFlags
                    if (TesmapsRuntime.store(this@SmokeTestForegroundService).getVideoSource() == VideoSourceKind.ANDROID_AUTO) {
                        switchVideoSource()
                    }
                }

                val nextThermalGov = isThermalGovernorActive(tuning)
                if (nextThermalGov != prevThermalGov) {
                    prevThermalGov = nextThermalGov
                    onThermalGovernorFlagChanged(nextThermalGov)
                }
            }
        }

        serviceScope.launch {
            TesmapsRuntime.screenVisible.flatMapLatest { visible ->
                if (visible) telemetry.latestSample.filterNotNull() else emptyFlow()
            }.collect { sample ->
                TesmapsRuntime.updateState {
                    it.copy(
                        videoSentFps = sample.videoSentFps,
                        videoDrops = sample.videoFramesDroppedTotal,
                        pssMb = sample.pssMb,
                        browserRttMs = sample.browserRttMs,
                    )
                }
            }
        }
    }

    private fun sendControlMessage(message: WireFormat.ControlMessage) {
        if (!clientConnected.get()) return
        val bytes = WireFormat.encodeControlMessage(message)
        val sent = when (activeLink.mode) {
            TransportMode.WEBSOCKET -> webSockets.sendControl(bytes)
            TransportMode.WEBTRANSPORT -> wtBridge.sendControl(wtHandle.get(), bytes)
            null -> false
        }
        if (sent) {
            telemetry.counters.controlMessagesSent.incrementAndGet()
        }
    }

    private fun sendSmokeEvent(
        event: String,
        status: String,
        detail: String? = null,
        metrics: kotlinx.serialization.json.JsonObject? = null,
        scoSetupMs: Long? = null,
        rmsDb: Double? = null,
        peakDb: Double? = null,
        micStartupMs: Long? = null,
        error: String? = null,
    ) {
        sendControlMessage(
            WireFormat.ControlMessage.SmokeEvent(
                event = event,
                status = status,
                detail = detail,
                metrics = metrics,
                cmd = event,
                scoSetupMs = scoSetupMs,
                rmsDb = rmsDb,
                peakDb = peakDb,
                micStartupMs = micStartupMs,
                error = error,
            )
        )
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tesmaps:SmokeTestWakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                telemetry.counters.wakeLockHeld.set(1L)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to acquire WakeLock: ${t.message}")
        }
    }

    /** Guarded by [encoderLock], like the video source it serves. */
    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "tesmaps:SmokeTestWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                telemetry.counters.wifiLockHeld.set(1L)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to acquire WifiLock: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            try {
                if (it.isHeld) it.release()
            } catch (_: Throwable) {
            }
        }
        wakeLock = null
        telemetry.counters.wakeLockHeld.set(0L)
    }

    private fun releaseWifiLock() {
        wifiLock?.let {
            try {
                if (it.isHeld) it.release()
            } catch (_: Throwable) {
            }
        }
        wifiLock = null
        telemetry.counters.wifiLockHeld.set(0L)
    }

    private fun promoteForeground(includeMicrophone: Boolean, statusText: String) {
        val fgsType = if (includeMicrophone) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        val notification = buildNotification(statusText)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        isInForeground = true
    }

    private fun readyStatusText() =
        if (clientConnected.get()) "On the car screen" else "Waiting for the car"

    /**
     * Android lets a background app record only if its service took the microphone type while the app was on screen.
     * In the car the phone is locked when voice input starts, so the service takes the type at the start and keeps it.
     */
    private fun promoteForegroundForVoice(statusText: String) {
        val wanted = TesmapsRuntime.store(this).getVideoSource() == VideoSourceKind.ANDROID_AUTO &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        try {
            promoteForeground(includeMicrophone = wanted, statusText = statusText)
        } catch (e: SecurityException) {
            telemetry.recordEvent("fgs_mic_security_exception", e.message)
            promoteForeground(includeMicrophone = false, statusText = statusText)
        }
    }

    private fun stopForegroundIfIdle() {
        if (!serverRunning.get() && isInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
            stopSelf()
        }
    }

    private fun updateNotification(statusText: String) {
        if (!isInForeground) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, SmokeTestForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("tesmaps")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Streaming",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shown while tesmaps streams or waits for the car"
        }
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
        stopSmokeServer()
        hfpScoManager.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SmokeTestFgs"
        private const val CHANNEL_ID = "tesmaps_smoke_channel"
        private const val NOTIFICATION_ID = 4433
        private const val DROP_IDR_INTERVAL_MS = 500L
        private const val THERMAL_TICK_INTERVAL_MS = 5_000L
        private const val WT_BIND_IP = "0.0.0.0"
        const val WT_PORT = 4433

        /** The synthetic encoder keeps its own pace, even when the car stops reading. */
        private val SYNTHETIC_PRODUCER = VideoProducer {}
        /** AAP flags negotiated only at session init (toggling any of these restarts Android Auto). */
        internal val AAP_SESSION_INIT_FLAGS: Set<Flag> = setOf(
            Flag.FLOW,
            Flag.AAP_WINDOW,
            Flag.AES128,
            Flag.NATIVE_FIT,
        )

        internal fun aapSessionInitFlags(tuning: Tuning): Set<Flag> =
            tuning.flags.filterTo(mutableSetOf()) { it in AAP_SESSION_INIT_FLAGS }

        internal fun isThermalGovernorActive(tuning: Tuning): Boolean = Flag.THERMAL_GOV in tuning

        /**
         * Updates [governor] when `Flag.THERMAL_GOV` toggles, returning the user's target preset to restore
         * (even if currently disconnected) when disabled while stepped down, or `null` if no preset switch is needed.
         */
        internal fun resolveThermalGovernorToggle(
            governor: ThermalGovernor,
            enabled: Boolean,
            activePreset: VideoPreset,
        ): VideoPreset? {
            if (enabled) {
                governor.reset(activePreset)
                return null
            }
            val target = governor.targetPreset
            val wasSteppedDown = governor.isSteppedDown
            governor.reset(target)
            return if (wasSteppedDown && target != activePreset) target else null
        }

        const val ACTION_START = "com.tesmaps.app.action.START"
        const val ACTION_STOP = "com.tesmaps.app.action.STOP"
        const val ACTION_UPDATE_VIDEO_PRESET = "com.tesmaps.app.action.UPDATE_VIDEO_PRESET"
        const val ACTION_UPDATE_HFP_PADDING = "com.tesmaps.app.action.UPDATE_HFP_PADDING"
        const val ACTION_UPDATE_TRANSPORT = "com.tesmaps.app.action.UPDATE_TRANSPORT"
        const val ACTION_UPDATE_VIDEO_SOURCE = "com.tesmaps.app.action.UPDATE_VIDEO_SOURCE"
        const val ACTION_FORCE_IDR = "com.tesmaps.app.action.FORCE_IDR"
        const val ACTION_TEST_WEBAUDIO = "com.tesmaps.app.action.TEST_WEBAUDIO"
        const val ACTION_TEST_HFP_SCO = "com.tesmaps.app.action.TEST_HFP_SCO"
        const val ACTION_TEST_MIC_SCO = "com.tesmaps.app.action.TEST_MIC_SCO"
        const val ACTION_TEST_MIC_PIXEL = "com.tesmaps.app.action.TEST_MIC_PIXEL"
        const val ACTION_STOP_MIC = "com.tesmaps.app.action.STOP_MIC"

        const val EXTRA_PAIRING_CODE = "extra_pairing_code"
        const val EXTRA_VIRTUAL_IP = "extra_virtual_ip"
        const val EXTRA_TARGET_IP = "extra_target_ip"
        const val EXTRA_USE_VPN = "extra_use_vpn"
        const val EXTRA_VIDEO_PRESET = "extra_video_preset"
        const val EXTRA_HFP_PADDING_MS = "extra_hfp_padding_ms"

        fun startServer(
            context: Context,
            pairingCode: String,
            virtualIp: VirtualIpPreset,
            targetIp: String = virtualIp.ip,
            useVpn: Boolean = virtualIp.requiresVpn,
            videoPreset: VideoPreset,
            hfpPaddingMs: Int,
        ) {
            val intent = Intent(context, SmokeTestForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PAIRING_CODE, pairingCode)
                putExtra(EXTRA_VIRTUAL_IP, virtualIp.ip)
                putExtra(EXTRA_TARGET_IP, targetIp)
                putExtra(EXTRA_USE_VPN, useVpn)
                putExtra(EXTRA_VIDEO_PRESET, videoPreset.id)
                putExtra(EXTRA_HFP_PADDING_MS, hfpPaddingMs)
            }
            context.startForegroundService(intent)
        }

        fun sendAction(context: Context, action: String, extras: (Intent.() -> Unit)? = null) {
            val intent = Intent(context, SmokeTestForegroundService::class.java).apply {
                this.action = action
                extras?.invoke(this)
            }
            context.startService(intent)
        }
    }
}
