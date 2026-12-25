package com.tesmaps.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetrySerializationTest {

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
}
