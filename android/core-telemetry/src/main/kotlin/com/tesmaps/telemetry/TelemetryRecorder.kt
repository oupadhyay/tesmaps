package com.tesmaps.telemetry

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Samples [TelemetryCounters] and Android OS health metrics every 5 s, and memory once a minute, into a
 * [SessionLog] in `getExternalFilesDir("telemetry")`. Nothing leaves the phone unless the user shares the file.
 */
class TelemetryRecorder(
    context: Context,
    private val appVersion: String,
    /** Texts that must never reach the file, such as the pairing code. */
    secrets: () -> List<String>,
    val counters: TelemetryCounters = TelemetryCounters(),
) {
    private val appContext = context.applicationContext
    private val batteryManager = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val log = SessionLog(resolveTelemetryDir(), PrivacyFilter(secrets)) {
        Log.w(TAG, "Failed writing telemetry", it)
    }

    private val _latestSample = MutableStateFlow<TelemetrySample?>(null)
    val latestSample: StateFlow<TelemetrySample?> = _latestSample.asStateFlow()

    @Volatile
    private var samplerJob: Job? = null

    @Volatile
    private var sessionStartElapsedMs: Long = SystemClock.elapsedRealtime()

    fun start() {
        if (samplerJob?.isActive == true) return
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        log.start()
        recordEvent("session_start", data = buildJsonObject { put("appVersion", appVersion) })

        samplerJob = scope.launch {
            var prevEncoded = counters.videoFramesEncoded.get()
            var prevSent = counters.videoFramesSent.get()
            var prevVideoBytes = counters.videoBytesSent.get()
            var prevSampleTimeMs = SystemClock.elapsedRealtime()

            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                val nowElapsed = SystemClock.elapsedRealtime()
                val elapsedSec = ((nowElapsed - prevSampleTimeMs).coerceAtLeast(1L)) / 1000.0
                prevSampleTimeMs = nowElapsed

                val curEncoded = counters.videoFramesEncoded.get()
                val curSent = counters.videoFramesSent.get()
                val curVideoBytes = counters.videoBytesSent.get()

                val encFps = ((curEncoded - prevEncoded) / elapsedSec).toInt().coerceAtLeast(0)
                val sentFps = ((curSent - prevSent) / elapsedSec).toInt().coerceAtLeast(0)
                val bitrateKbps = (((curVideoBytes - prevVideoBytes) * 8.0) / 1000.0 / elapsedSec)
                    .toInt()
                    .coerceAtLeast(0)

                prevEncoded = curEncoded
                prevSent = curSent
                prevVideoBytes = curVideoBytes

                val sample = collectSample(
                    encFps = encFps,
                    sentFps = sentFps,
                    bitrateKbps = bitrateKbps,
                    uptimeSec = (nowElapsed - sessionStartElapsedMs) / 1000L,
                )
                _latestSample.value = sample
                log.append(sample.toJson())
            }
        }
    }

    fun stop() {
        samplerJob?.cancel()
        samplerJob = null
        recordEvent("session_stop")
        log.stop()
    }

    fun updateBrowserTelemetry(snapshot: JsonObject, rttMs: Double? = null) {
        if (rttMs != null) {
            counters.setBrowserRttMs(rttMs)
        }
        recordEvent("browser_telemetry", data = snapshot)
    }

    fun recordEvent(event: String, detail: String? = null, data: JsonObject? = null) {
        log.append(TelemetryJson.event(event, detail, data))
    }

    /**
     * Builds an Android Share Sheet intent for the JSONL telemetry file using [FileProvider].
     */
    fun createShareIntent(authority: String = "${appContext.packageName}.fileprovider"): Intent {
        val file = checkNotNull(log.fileForExport()) { "nothing recorded yet" }
        val uri = FileProvider.getUriForFile(appContext, authority, file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "tesmaps telemetry (${file.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Export tesmaps telemetry").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun collectSample(
        encFps: Int,
        sentFps: Int,
        bitrateKbps: Int,
        uptimeSec: Long,
    ): TelemetrySample {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = (rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB
        val jvmMaxMb = rt.maxMemory() / BYTES_PER_MB
        val memory = currentMemory()

        val batteryPct = batteryManager
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
            ?: -1
        val batteryCharging = batteryManager?.isCharging ?: false
        val screenOn = powerManager?.isInteractive ?: true
        val dozeMode = powerManager?.isDeviceIdleMode ?: false

        return TelemetrySample(
            tsMs = System.currentTimeMillis(),
            uptimeSec = uptimeSec,
            jvmHeapUsedMb = round2(jvmUsedMb),
            jvmHeapMaxMb = round2(jvmMaxMb),
            nativeHeapMb = round2(memory.nativeHeapMb),
            pssMb = round2(memory.pssMb),
            rssMb = round2(memory.rssMb),
            videoEncodedFps = encFps,
            videoSentFps = sentFps,
            videoFramesDroppedTotal = counters.videoFramesDropped.get(),
            videoKeyframesTotal = counters.videoKeyframesSent.get(),
            videoBitrateKbps = bitrateKbps,
            videoWidth = counters.videoWidth.get().toInt(),
            videoHeight = counters.videoHeight.get().toInt(),
            audioFramesTotal = counters.audioFramesSent.get(),
            idrRequestsTotal = counters.idrRequestsReceived.get(),
            touchEventsTotal = counters.touchEventsReceived.get(),
            hfpScoSetupMs = counters.lastScoSetupMs.get(),
            micStartupMs = counters.lastMicStartupMs.get(),
            micRmsDbfs = round2(counters.getMicRmsDbfs()),
            batteryPct = batteryPct,
            batteryCharging = batteryCharging,
            screenOn = screenOn,
            dozeMode = dozeMode,
            wakeLockHeld = counters.wakeLockHeld.get() != 0L,
            wifiLockHeld = counters.wifiLockHeld.get() != 0L,
            vpnActive = counters.vpnActive.get() != 0L,
            wtServerActive = counters.wtServerActive.get() != 0L,
            clientConnected = counters.clientConnected.get() != 0L,
            scoActive = counters.scoActive.get() != 0L,
            browserRttMs = counters.getBrowserRttMs()?.let { round2(it) },
            videoDropsQueueFullTotal = counters.videoDropsQueueFull.get(),
            videoDropsUntilKeyframeTotal = counters.videoDropsUntilKeyframe.get(),
            sourceFrameGapMs = counters.frameGaps.drain(),
            touchDelayMs = counters.touchDelays.drain(),
            thermalStatus = counters.thermalStatus.get().toInt(),
            link = counters.link.get(),
            phoneWifiBand = phoneWifiBand(),
        )
    }

    private class Memory(val atElapsedMs: Long, val nativeHeapMb: Double, val pssMb: Double, val rssMb: Double)

    @Volatile
    private var lastMemory: Memory? = null

    /** Android walks every memory mapping of the process to count this, so repeat the last value for a while. */
    private fun currentMemory(): Memory {
        val now = SystemClock.elapsedRealtime()
        lastMemory?.takeIf { now - it.atElapsedMs < MEMORY_INTERVAL_MS }?.let { return it }
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = memInfo.totalPss / 1024.0
        return Memory(
            atElapsedMs = now,
            nativeHeapMb = Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB,
            pssMb = pssMb,
            rssMb = readProcessRssMb(fallbackMb = pssMb),
        ).also { lastMemory = it }
    }

    private fun readProcessRssMb(fallbackMb: Double): Double {
        return try {
            val statusFile = File("/proc/self/status")
            if (!statusFile.canRead()) return fallbackMb
            statusFile.useLines { lines ->
                val vmRss = lines.firstOrNull { it.startsWith("VmRSS:") } ?: return fallbackMb
                val kb = vmRss.removePrefix("VmRSS:").trim().split(' ', '\t').firstOrNull()?.toLongOrNull()
                    ?: return fallbackMb
                kb / 1024.0
            }
        } catch (_: Throwable) {
            fallbackMb
        }
    }

    private fun resolveTelemetryDir(): File {
        val dir = appContext.getExternalFilesDir("telemetry")
            ?: File(appContext.filesDir, "telemetry")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @Suppress("DEPRECATION") // The replacement needs a network callback; the frequency is not private data.
    private fun phoneWifiBand(): String? = when (wifiManager?.connectionInfo?.frequency ?: 0) {
        in 2_400..2_500 -> "2.4 GHz"
        in 4_900..5_900 -> "5 GHz"
        in 5_901..7_200 -> "6 GHz"
        else -> null
    }

    private fun round2(value: Double): Double = kotlin.math.round(value * 100.0) / 100.0

    companion object {
        private const val TAG = "TelemetryRecorder"
        private const val SAMPLE_INTERVAL_MS = 5_000L
        private const val MEMORY_INTERVAL_MS = 60_000L
        private const val BYTES_PER_MB = 1024.0 * 1024.0
    }
}
