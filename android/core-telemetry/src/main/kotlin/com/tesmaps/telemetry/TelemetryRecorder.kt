package com.tesmaps.telemetry

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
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
 * Samples [TelemetryCounters] and Android OS health metrics every 5 s, and the costly ones less often, into a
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

    init {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // The lines before a crash say the most. The time limit keeps a stuck disk from hiding the crash itself.
            runCatching {
                recordEvent("crash", "${error.javaClass.simpleName} in ${thread.name}")
                log.flush(CRASH_FLUSH_MS)
            }
            next?.uncaughtException(thread, error)
        }
    }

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
            var prevCpuMs = Process.getElapsedCpuTime()
            var prevAllocated = javaAllocatedBytes()
            val threads = ThreadCpu(msPerTick = 1000.0 / Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1))
            threads.sinceLastCall()
            var threadsAtMs = prevSampleTimeMs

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

                val cpuMs = Process.getElapsedCpuTime()
                val allocated = javaAllocatedBytes()

                val sample = collectSample(
                    encFps = encFps,
                    sentFps = sentFps,
                    bitrateKbps = bitrateKbps,
                    uptimeSec = (nowElapsed - sessionStartElapsedMs) / 1000L,
                    cpuMsPerSec = (cpuMs - prevCpuMs) / elapsedSec,
                    allocKbPerSec = ((allocated - prevAllocated) / 1024 / elapsedSec).toInt(),
                )
                prevCpuMs = cpuMs
                prevAllocated = allocated
                _latestSample.value = sample
                log.append(sample.toJson())

                if (nowElapsed - threadsAtMs >= THREADS_INTERVAL_MS) {
                    val seconds = (nowElapsed - threadsAtMs) / 1000.0
                    threadsAtMs = nowElapsed
                    val used = threads.sinceLastCall()
                    log.append(TelemetryJson.event("cpu_threads", data = buildJsonObject {
                        used.forEach { (name, ms) -> put(name, round2(ms / seconds)) }
                    }))
                }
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
        log.append(TelemetryJson.event("browser_telemetry", data = snapshot))
    }

    /** For things that happen now and then. Goes to the disk at once, together with the routine lines before it. */
    fun recordEvent(event: String, detail: String? = null, data: JsonObject? = null) {
        log.append(TelemetryJson.event(event, detail, data), urgent = true)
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
        cpuMsPerSec: Double,
        allocKbPerSec: Int,
    ): TelemetrySample {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = (rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB
        val jvmMaxMb = rt.maxMemory() / BYTES_PER_MB
        val slow = slowValues()

        // Android keeps the last battery report, so this one question answers four.
        val battery = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryScale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val batteryPct = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }?.let { it * 100 / batteryScale } ?: -1
        val batteryCharging = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_CHARGING
        val batteryCurrentUa = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeIf { it != Int.MIN_VALUE && it != 0 }
        val screenOn = powerManager?.isInteractive ?: true
        val dozeMode = powerManager?.isDeviceIdleMode ?: false

        return TelemetrySample(
            tsMs = System.currentTimeMillis(),
            uptimeSec = uptimeSec,
            jvmHeapUsedMb = round2(jvmUsedMb),
            jvmHeapMaxMb = round2(jvmMaxMb),
            nativeHeapMb = round2(slow.nativeHeapMb),
            pssMb = round2(slow.pssMb),
            rssMb = round2(slow.rssMb),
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
            phoneWifiBand = slow.phoneWifiBand,
            thermalHeadroom = counters.thermalHeadroom.get().takeUnless { it.isNaN() }?.let { round2(it.toDouble()) },
            batteryCurrentMa = batteryCurrentUa?.let { it / 1000 },
            batteryVoltageMv = battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)?.takeIf { it > 0 },
            batteryTempC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.takeIf { it != 0 }?.let { it / 10.0 },
            cpuMsPerSec = round2(cpuMsPerSec),
            javaAllocKbPerSec = allocKbPerSec,
            flowControl = counters.flowControl.get() != 0L,
            videoInFlight = counters.videoInFlight.get().toInt(),
            videoDeliveryMs = counters.videoDelivery.drain(),
            flowStallsTotal = counters.flowStalls.get(),
            videoRestartsTotal = counters.videoRestarts.get(),
            maxFps = counters.maxFps.get().toInt(),
            heatRuleFps = counters.heatRuleFps.get().toInt(),
        )
    }

    private fun javaAllocatedBytes(): Long = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L

    private class SlowValues(
        val atElapsedMs: Long,
        val nativeHeapMb: Double,
        val pssMb: Double,
        val rssMb: Double,
        val phoneWifiBand: String?,
    )

    @Volatile
    private var lastSlowValues: SlowValues? = null

    /** Android walks every memory mapping of the process to count this, so repeat the last value for a while. */
    private fun slowValues(): SlowValues {
        val now = SystemClock.elapsedRealtime()
        lastSlowValues?.takeIf { now - it.atElapsedMs < SLOW_INTERVAL_MS }?.let { return it }
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = memInfo.totalPss / 1024.0
        return SlowValues(
            atElapsedMs = now,
            nativeHeapMb = Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB,
            pssMb = pssMb,
            rssMb = readProcessRssMb(fallbackMb = pssMb),
            phoneWifiBand = phoneWifiBand(),
        ).also { lastSlowValues = it }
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
        private const val SLOW_INTERVAL_MS = 300_000L
        private const val THREADS_INTERVAL_MS = 60_000L
        private const val CRASH_FLUSH_MS = 1_000L
        private const val BYTES_PER_MB = 1024.0 * 1024.0
    }
}
