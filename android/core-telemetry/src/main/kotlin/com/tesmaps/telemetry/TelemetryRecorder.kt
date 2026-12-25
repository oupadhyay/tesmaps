package com.tesmaps.telemetry

import android.content.Context
import android.content.Intent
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
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

/**
 * Samples [TelemetryCounters] and Android OS health metrics every 5 s, and memory once a minute, into a
 * [TelemetryRingBuffer] and writes rolling JSONL logs to `getExternalFilesDir("telemetry")`.
 */
class TelemetryRecorder(
    context: Context,
    val counters: TelemetryCounters = TelemetryCounters(),
) {
    private val appContext = context.applicationContext
    private val batteryManager = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val ringBuffer = TelemetryRingBuffer<TelemetrySample>(TelemetryRingBuffer.DEFAULT_CAPACITY)

    private val _latestSample = MutableStateFlow<TelemetrySample?>(null)
    val latestSample: StateFlow<TelemetrySample?> = _latestSample.asStateFlow()

    private val latestBrowserTelemetry = AtomicReference<JsonObject?>(null)
    private val writerLock = Any()

    @Volatile
    private var samplerJob: Job? = null

    @Volatile
    private var activeFile: File? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var sessionStartElapsedMs: Long = SystemClock.elapsedRealtime()

    fun start() {
        if (samplerJob?.isActive == true) return
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        openSessionFile()
        recordEvent("session_start", "Phase 0 telemetry recorder started")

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
                ringBuffer.add(sample)
                _latestSample.value = sample
                appendLine(sample.toJsonLine())
            }
        }
    }

    fun stop() {
        samplerJob?.cancel()
        samplerJob = null
        recordEvent("session_stop", "Phase 0 telemetry recorder stopped")
        closeSessionFile()
    }

    fun updateBrowserTelemetry(snapshot: JsonObject, rttMs: Double? = null) {
        latestBrowserTelemetry.set(snapshot)
        if (rttMs != null) {
            counters.setBrowserRttMs(rttMs)
        }
        appendLine(TelemetryJson.eventLine(event = "browser_telemetry", data = snapshot))
    }

    fun recordEvent(event: String, detail: String? = null, data: JsonObject? = null) {
        val line = TelemetryJson.eventLine(event = event, detail = detail, data = data)
        appendLine(line)
    }

    /**
     * Ensures an exportable JSONL file exists in `getExternalFilesDir("telemetry")`
     * (flushing the current file or writing the in-memory ring buffer snapshot if idle)
     * and returns it.
     */
    fun prepareExportFile(): File {
        synchronized(writerLock) {
            writer?.let {
                try {
                    it.flush()
                } catch (_: Throwable) {
                }
            }
            val current = activeFile
            if (current != null && current.exists() && current.length() > 0L) {
                return current
            }
            val dir = resolveTelemetryDir()
            val exportFile = File(dir, "tesmaps-phase0-export-${utcTimestamp()}.jsonl")
            BufferedWriter(FileWriter(exportFile, false)).use { out ->
                val samples = ringBuffer.snapshot()
                if (samples.isEmpty()) {
                    out.write(TelemetryJson.eventLine("export_empty", "No samples recorded yet"))
                    out.newLine()
                } else {
                    for (s in samples) {
                        out.write(s.toJsonLine())
                        out.newLine()
                    }
                }
            }
            return exportFile
        }
    }

    /**
     * Builds an Android Share Sheet intent for the JSONL telemetry file using [FileProvider].
     */
    fun createShareIntent(authority: String = "${appContext.packageName}.fileprovider"): Intent {
        val file = prepareExportFile()
        val uri = FileProvider.getUriForFile(appContext, authority, file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "tesmaps Phase 0 Telemetry (${file.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Export tesmaps Telemetry JSONL").apply {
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
            lastTouchXNorm = counters.lastTouchXNorm.get().toInt(),
            lastTouchYNorm = counters.lastTouchYNorm.get().toInt(),
            lastTouchAction = counters.lastTouchAction.get().toInt(),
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
            browserTelemetry = latestBrowserTelemetry.get(),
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

    private fun openSessionFile() = synchronized(writerLock) {
        closeSessionFileLocked()
        try {
            val dir = resolveTelemetryDir()
            pruneOldFiles(dir)
            val file = File(dir, "tesmaps-phase0-${utcTimestamp()}.jsonl")
            activeFile = file
            writer = BufferedWriter(FileWriter(file, true))
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to open telemetry JSONL file", t)
        }
    }

    private fun appendLine(line: String) {
        synchronized(writerLock) {
            try {
                val file = activeFile
                if (file != null && file.length() > MAX_FILE_BYTES) {
                    openSessionFile()
                }
                val w = writer ?: return@synchronized
                w.write(line)
                w.newLine()
                w.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing telemetry line: ${t.message}")
            }
        }
    }

    private fun closeSessionFile() = synchronized(writerLock) {
        closeSessionFileLocked()
    }

    private fun closeSessionFileLocked() {
        val w = writer
        writer = null
        if (w != null) {
            try {
                w.flush()
                w.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size > MAX_RETAINED_FILES) {
            files.drop(MAX_RETAINED_FILES).forEach { it.delete() }
        }
    }

    private fun utcTimestamp(): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun round2(value: Double): Double = kotlin.math.round(value * 100.0) / 100.0

    companion object {
        private const val TAG = "TelemetryRecorder"
        private const val SAMPLE_INTERVAL_MS = 5_000L
        private const val MEMORY_INTERVAL_MS = 60_000L
        private const val BYTES_PER_MB = 1024.0 * 1024.0
        private const val MAX_FILE_BYTES = 10L * 1024L * 1024L
        private const val MAX_RETAINED_FILES = 15
    }
}
