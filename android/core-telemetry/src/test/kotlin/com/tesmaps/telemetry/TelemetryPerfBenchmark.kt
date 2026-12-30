package com.tesmaps.telemetry

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Frozen shared benchmark for PrivacyFilter CPU/allocs and SessionLog disk write overhead over a 1-hour drive (3600 events).
 * Run with `-Dtesmaps.bench=true`.
 */
class TelemetryPerfBenchmark {
    @get:Rule
    val folder = TemporaryFolder()

    private fun threadAllocBytes(): Long = runCatching {
        val mf = Class.forName("java.lang.management.ManagementFactory")
        val bean = mf.getMethod("getThreadMXBean").invoke(null)
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        val m = iface.getMethod("getCurrentThreadAllocatedBytes")
        (m.invoke(bean) as Long)
    }.getOrDefault(-1L)

    private fun realisticBrowserTelemetry(i: Int) = TelemetryJson.event(
        "browser_telemetry",
        data = buildJsonObject {
            put("type", "telemetry")
            put("tsMs", 1_798_510_000_000L + i * 1000L)
            put("link", "udp")
            put("rttMs", 14.5)
            put("rxFps", 59.8)
            put("renderFps", 59.5)
            put("rxTotal", i * 60)
            put("drawnTotal", i * 60 - (i / 10))
            put("freezes", 0)
            put("droppedFrames", i / 10)
            put("bufferedFrames", 1)
            put("bufferDelayMs", 12)
            put("decodeQueueSize", 0)
            put("codec", "avc1.420020")
            put("videoWidth", 1920)
            put("videoHeight", 1080)
            put("renderer", "webgl2")
            put("audioMode", "bt")
            put("audioState", "running")
            put("audioBufferMs", 0)
            put("audioUnderruns", 0)
            put("visibilityState", "visible")
        },
    )

    @Test
    fun benchmarkPrivacyFilterAndSessionLog() {
        assumeTrue(System.getenv("TESMAPS_BENCH") == "1" || System.getProperty("tesmaps.bench") == "true")
        val filter = PrivacyFilter { listOf("TESMAPS1") }
        val events = Array(3600) { realisticBrowserTelemetry(it) }

        // Warmup
        repeat(300) { filter.clean(events[it]) }

        val allocBefore = threadAllocBytes()
        val t0 = System.nanoTime()
        var checksum = 0
        for (ev in events) {
            checksum += filter.clean(ev).size
        }
        val privacyNs = System.nanoTime() - t0
        val allocAfter = threadAllocBytes()

        // Measure SessionLog wall-clock ingestion for 1-hour drive
        var now = 1_798_510_000_000L
        val log = SessionLog(folder.newFolder(), filter, now = { now })
        log.start()
        val logStartNs = System.nanoTime()
        for (ev in events) {
            now += 1000L
            log.append(ev)
        }
        log.stop()
        log.flush()
        val logElapsedMs = (System.nanoTime() - logStartNs) / 1_000_000.0

        // DurationStats hot-path mark + drain benchmark (60fps for 60s = 3600 marks)
        val stats = DurationStats(1024)
        repeat(600) { stats.mark(it * 16_666_667L) }
        stats.drain()
        val dsAllocBefore = threadAllocBytes()
        val dsT0 = System.nanoTime()
        repeat(12) { sec ->
            repeat(300) { i -> stats.mark((sec * 300L + i) * 16_666_667L) }
            stats.drain()
        }
        val dsNs = System.nanoTime() - dsT0
        val dsAllocAfter = threadAllocBytes()

        println(
            """BENCH_JSON:{"suite":"telemetry_privacy_and_log","events":${events.size},"privacy_us_per_event":${"%.2f".format(privacyNs / 1000.0 / events.size)},"privacy_alloc_bytes_per_event":${"%.1f".format(if (allocBefore >= 0) (allocAfter - allocBefore).toDouble() / events.size else -1.0)},"session_log_1hr_ms":${"%.1f".format(logElapsedMs)},"duration_stats_ns_per_mark":${"%.1f".format(dsNs.toDouble() / 3600.0)},"duration_stats_alloc_bytes":${if (dsAllocBefore >= 0) dsAllocAfter - dsAllocBefore else -1},"checksum":$checksum}"""
        )
    }
}
