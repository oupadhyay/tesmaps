package com.tesmaps.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * What one telemetry line costs, on the thread that reports it and on the log's own thread.
 *
 * Runs only with `TESMAPS_BENCH=1`. It uses nothing that is newer than 0.4.1, so the same file runs on that version.
 */
class TelemetryCostBench {
    @get:Rule val folder = TemporaryFolder()

    /** By reflection, because Android's class library does not have it. */
    private val meter: Any = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val meterType = Class.forName("com.sun.management.ThreadMXBean")
    private val cpuTime = meterType.getMethod("getThreadCpuTime", Long::class.java)
    private val allocated = meterType.getMethod("getThreadAllocatedBytes", Long::class.java)

    @Test
    fun costOfAPageReportAndASample() {
        assumeTrue(System.getenv("TESMAPS_BENCH") == "1")
        measure("page report", PAGE)
        measure("sample", SAMPLE)
    }

    private fun measure(name: String, text: String) {
        val data = Json.parseToJsonElement(text).jsonObject
        val log = SessionLog(folder.newFolder(), PrivacyFilter { listOf("TESTCODE") }, maxFileBytes = Long.MAX_VALUE)
        log.start()
        log.flush()
        val report = { log.append(TelemetryJson.event("browser_telemetry", data = data)) }
        // The first rounds only warm up the compiler.
        repeat(ROUNDS) { round ->
            // An earlier measurement leaves its log thread behind.
            val disk = Thread.getAllStackTraces().keys.filter { it.name == "tesmaps-log" }.maxOf { it.id }
            val me = Thread.currentThread().id
            val before = longArrayOf(cpu(me), bytes(me), cpu(disk), bytes(disk))
            repeat(LINES) { report() }
            val mine = longArrayOf(cpu(me), bytes(me))
            log.flush()
            if (round == ROUNDS - 1) {
                println(
                    "TELEMETRY $name: caller %d ns %d B, log thread %d ns %d B per line".format(
                        (mine[0] - before[0]) / LINES, (mine[1] - before[1]) / LINES,
                        (cpu(disk) - before[2]) / LINES, (bytes(disk) - before[3]) / LINES,
                    ),
                )
            }
        }
        log.stop()
        log.flush()
    }

    private fun cpu(thread: Long) = cpuTime.invoke(meter, thread) as Long
    private fun bytes(thread: Long) = allocated.invoke(meter, thread) as Long

    private companion object {
        const val ROUNDS = 10
        const val LINES = 5_000

        /** The shape of a real report from the car page. */
        const val PAGE = """{"type":"telemetry","tsMs":1798506173974,"link":"udp","leftUdp":null,"rttMs":95.1,"rxFps":17.4,
            "renderFps":21.6,"rxTotal":608523,"drawnTotal":585838,"freezes":728,"arrivalGapMs":{"p50":38.4,"p95":114.4,"max":114.4},
            "droppedFrames":22115,"drops":{"catch_up":16164,"hidden":9,"backlog":183,"waiting_for_keyframe":5759,"decoder":0},
            "bufferedFrames":0,"bufferDelayMs":50,"touchSendMs":null,"decodeQueueSize":0,"codec":"avc1.420020","videoWidth":1280,
            "videoHeight":720,"renderer":"webgl2","audioMode":"bt","audioState":"running","audioBufferMs":0,"audioUnderruns":0,
            "visibilityState":"visible"}"""

        val SAMPLE = TelemetrySample(
            tsMs = 1_700_000_000_000L, uptimeSec = 42L, jvmHeapUsedMb = 24.5, jvmHeapMaxMb = 256.0, nativeHeapMb = 18.2,
            pssMb = 55.1, rssMb = 72.3, videoEncodedFps = 60, videoSentFps = 60, videoFramesDroppedTotal = 0L,
            videoKeyframesTotal = 21L, videoBitrateKbps = 7800, videoWidth = 1920, videoHeight = 1080, audioFramesTotal = 150L,
            idrRequestsTotal = 2L, touchEventsTotal = 14L, hfpScoSetupMs = 315L, micStartupMs = 48L, micRmsDbfs = -36.25,
            batteryPct = 87, batteryCharging = true, screenOn = true, dozeMode = false, wakeLockHeld = true, wifiLockHeld = true,
            vpnActive = true, wtServerActive = true, clientConnected = true, scoActive = false, browserRttMs = 3.4,
        ).toJson().toString()
    }
}
