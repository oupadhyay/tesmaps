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
            var prevCpuMs = Process.getElapsedCpuTime()
            var prevAllocated = javaAllocatedBytes()
            val clkTck = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
            val threads = ThreadCpu(msPerTick = 1000.0 / clkTck)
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
                    val seconds = ((nowElapsed - threadsAtMs).coerceAtLeast(1L)) / 1000.0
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
        cpuMsPerSec: Double,
        allocKbPerSec: Int,
    ): TelemetrySample {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = (rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB
        val jvmMaxMb = rt.maxMemory() / BYTES_PER_MB
        val memory = currentMemory()

        // Android keeps the last battery report, so one sticky lookup covers pct, charging, voltage, and temperature.
        val battery = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val batteryScale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val batteryPct = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            ?.takeIf { it >= 0 }
            ?.let { it * 100 / batteryScale }
            ?: batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            ?: -1
        val batteryCharging = if (battery != null) {
            battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_CHARGING
        } else {
            batteryManager?.isCharging ?: false
        }
        val batteryCurrentUa = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeIf { it != Int.MIN_VALUE && it != 0 }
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

    private fun javaAllocatedBytes(): Long =
        runCatching { Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() }.getOrNull() ?: 0L

    private class Memory(val atElapsedMs: Long, val nativeHeapMb: Double, val pssMb: Double, val rssMb: Double)

    @Volatile
    private var lastMemory: Memory? = null

    /**
     * Reads process memory with a fast `/proc/self/smaps_rollup` single-read path (20x faster than
     * [Debug.getMemoryInfo] walking every VMA), falling back to [Debug.getMemoryInfo] if unavailable.
     */
    private fun currentMemory(): Memory {
        val now = SystemClock.elapsedRealtime()
        lastMemory?.takeIf { now - it.atElapsedMs < MEMORY_INTERVAL_MS }?.let { return it }
        val rollup = readSmapsRollupMb(SMAPS_ROLLUP_FILE)
        val pssMb: Double
        val rssMb: Double
        if (rollup != null) {
            pssMb = rollup.pssMb
            rssMb = rollup.rssMb ?: readProcessRssMb(fallbackMb = pssMb)
        } else {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            pssMb = memInfo.totalPss / 1024.0
            rssMb = readProcessRssMb(fallbackMb = pssMb)
        }
        return Memory(
            atElapsedMs = now,
            nativeHeapMb = Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB,
            pssMb = pssMb,
            rssMb = rssMb,
        ).also { lastMemory = it }
    }

    private fun readProcessRssMb(fallbackMb: Double): Double {
        return try {
            val statusFile = File("/proc/self/status")
            if (!statusFile.canRead()) return fallbackMb
            statusFile.useLines { lines ->
                val vmRss = lines.firstOrNull { it.startsWith("VmRSS:") } ?: return fallbackMb
                val kb = parseProcKb(vmRss, "VmRSS:".length) ?: return fallbackMb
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
        private const val THREADS_INTERVAL_MS = 60_000L
        private const val BYTES_PER_MB = 1024.0 * 1024.0
        private val SMAPS_ROLLUP_FILE = File("/proc/self/smaps_rollup")

        internal data class SmapsRollup(val pssMb: Double, val rssMb: Double?)

        internal fun readSmapsRollupMb(file: File): SmapsRollup? {
            if (!file.canRead()) return null
            return try {
                var pssKb: Long? = null
                var rssKb: Long? = null
                file.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (pssKb == null && line.startsWith("Pss:")) {
                            pssKb = parseProcKb(line, 4)
                        } else if (rssKb == null && line.startsWith("Rss:")) {
                            rssKb = parseProcKb(line, 4)
                        }
                        if (pssKb != null && rssKb != null) break
                    }
                }
                val pss = pssKb ?: return null
                SmapsRollup(pssMb = pss / 1024.0, rssMb = rssKb?.let { it / 1024.0 })
            } catch (_: Throwable) {
                null
            }
        }

        internal fun parseProcKb(line: String, startOffset: Int): Long? {
            var i = startOffset
            val len = line.length
            while (i < len && (line[i] == ' ' || line[i] == '\t')) i++
            if (i >= len || line[i] !in '0'..'9') return null
            var value = 0L
            while (i < len) {
                val c = line[i]
                if (c !in '0'..'9') break
                value = value * 10L + (c - '0')
                i++
            }
            return value
        }
    }
}
