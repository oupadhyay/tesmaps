package com.tesmaps.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TelemetrySerializationTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun sampleSerializesToValidSingleLineJson() {
        val sample = TelemetrySample(
            tsMs = 1_700_000_000_000L,
            uptimeSec = 42L,
            jvmHeapUsedMb = 24.5,
            jvmHeapMaxMb = 256.0,
            nativeHeapMb = 18.2,
            pssMb = 55.1,
            rssMb = 72.3,
            videoEncodedFps = 60,
            videoSentFps = 60,
            videoFramesDroppedTotal = 0L,
            videoKeyframesTotal = 21L,
            videoBitrateKbps = 7800,
            videoWidth = 1920,
            videoHeight = 1080,
            audioFramesTotal = 150L,
            idrRequestsTotal = 2L,
            touchEventsTotal = 14L,
            hfpScoSetupMs = 315L,
            micStartupMs = 48L,
            micRmsDbfs = -36.25,
            batteryPct = 87,
            batteryCharging = true,
            screenOn = true,
            dozeMode = false,
            wakeLockHeld = true,
            wifiLockHeld = true,
            vpnActive = true,
            wtServerActive = true,
            clientConnected = true,
            scoActive = false,
            browserRttMs = 3.4,
            sourceFrameGapMs = DurationStats.Summary(count = 300, p50 = 16.7, p95 = 21.0, max = 90.0),
        )

        val line = sample.toJson().toString()
        assertTrue(!line.contains('\n'))
        assertTrue(line.contains("\"videoSentFps\":60"))
        assertTrue(line.contains("\"p95\":21.0"))
        assertTrue(line.contains("\"hfpScoSetupMs\":315"))
    }

    @Test
    fun countersStoreFixedPointMicAndRttAccurately() {
        val counters = TelemetryCounters()
        counters.setMicRmsDbfs(-41.75)
        counters.setBrowserRttMs(5.25)

        assertEquals(-41.75, counters.getMicRmsDbfs(), 0.01)
        assertEquals(5.25, counters.getBrowserRttMs()!!, 0.01)
    }

    @Test
    fun readsPssAndRssFromSmapsRollupAndHandlesMissingOrMalformedFiles() {
        val valid = folder.newFile("smaps_rollup").apply {
            writeText(
                """
                12c00000-7ffffffffff0 ---p 00000000 00:00 0 [rollup]
                Rss:               74240 kB
                Pss:               56320 kB
                Pss_Anon:          32100 kB
                """.trimIndent(),
            )
        }
        val rollup = TelemetryRecorder.readSmapsRollupMb(valid)!!
        assertEquals(55.0, rollup.pssMb, 0.001)
        assertEquals(72.5, rollup.rssMb!!, 0.001)

        val pssOnly = folder.newFile("smaps_pss_only").apply {
            writeText("Pss:\t10240 kB\n")
        }
        val rollupPssOnly = TelemetryRecorder.readSmapsRollupMb(pssOnly)!!
        assertEquals(10.0, rollupPssOnly.pssMb, 0.001)
        assertNull(rollupPssOnly.rssMb)

        val malformed = folder.newFile("smaps_bad").apply {
            writeText("Rss: 1234 kB\nPss: notanumber\n")
        }
        assertNull(TelemetryRecorder.readSmapsRollupMb(malformed))
        assertNull(TelemetryRecorder.readSmapsRollupMb(folder.root.resolve("does_not_exist")))
    }

    @Test
    fun sampleIncludesFlowControlDeliveryLatencyAndThermalCpuFieldsWithSafeDefaults() {
        val sample = TelemetrySample(
            tsMs = 1_700_000_000_000L,
            uptimeSec = 60L,
            jvmHeapUsedMb = 20.0,
            jvmHeapMaxMb = 256.0,
            nativeHeapMb = 10.0,
            pssMb = 45.0,
            rssMb = 60.0,
            videoEncodedFps = 60,
            videoSentFps = 60,
            videoFramesDroppedTotal = 0L,
            videoKeyframesTotal = 2L,
            videoBitrateKbps = 6500,
            videoWidth = 1920,
            videoHeight = 1080,
            audioFramesTotal = 0L,
            idrRequestsTotal = 0L,
            touchEventsTotal = 0L,
            hfpScoSetupMs = -1L,
            micStartupMs = -1L,
            micRmsDbfs = -96.0,
            batteryPct = 80,
            batteryCharging = false,
            screenOn = false,
            dozeMode = false,
            wakeLockHeld = true,
            wifiLockHeld = true,
            vpnActive = false,
            wtServerActive = true,
            clientConnected = true,
            scoActive = false,
            thermalHeadroom = 0.85,
            batteryCurrentMa = -450,
            batteryVoltageMv = 4120,
            batteryTempC = 37.5,
            cpuMsPerSec = 142.3,
            javaAllocKbPerSec = 512,
            flowControl = true,
            videoInFlight = 3,
            videoDeliveryMs = DurationStats.Summary(count = 300, p50 = 12.4, p95 = 24.8, max = 41.0),
            flowStallsTotal = 1L,
            videoRestartsTotal = 2L,
            maxFps = 30,
            heatRuleFps = 30,
        )
        val line = sample.toJson().toString()
        assertTrue(line.contains("\"flowControl\":true"))
        assertTrue(line.contains("\"videoInFlight\":3"))
        assertTrue(line.contains("\"videoDeliveryMs\""))
        assertTrue(line.contains("\"p95\":24.8"))
        assertTrue(line.contains("\"flowStallsTotal\":1"))
        assertTrue(line.contains("\"videoRestartsTotal\":2"))
        assertTrue(line.contains("\"maxFps\":30"))
        assertTrue(line.contains("\"heatRuleFps\":30"))
        assertTrue(line.contains("\"cpuMsPerSec\":142.3"))
        assertTrue(line.contains("\"thermalHeadroom\":0.85"))
    }
}
