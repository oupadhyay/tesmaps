package com.tesmaps.telemetry

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

@Serializable
data class TelemetrySample(
    val kind: String = "sample",
    val tsMs: Long,
    val uptimeSec: Long,
    val jvmHeapUsedMb: Double,
    val jvmHeapMaxMb: Double,
    val nativeHeapMb: Double,
    val pssMb: Double,
    val rssMb: Double,
    val videoEncodedFps: Int,
    val videoSentFps: Int,
    val videoFramesDroppedTotal: Long,
    val videoKeyframesTotal: Long,
    val videoBitrateKbps: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val audioFramesTotal: Long,
    val idrRequestsTotal: Long,
    val touchEventsTotal: Long,
    val hfpScoSetupMs: Long,
    val micStartupMs: Long,
    val micRmsDbfs: Double,
    val batteryPct: Int,
    val batteryCharging: Boolean,
    val screenOn: Boolean,
    val dozeMode: Boolean,
    val wakeLockHeld: Boolean,
    val wifiLockHeld: Boolean,
    val vpnActive: Boolean,
    val wtServerActive: Boolean,
    val clientConnected: Boolean,
    val scoActive: Boolean,
    val browserRttMs: Double? = null,
    val videoDropsQueueFullTotal: Long = 0,
    val videoDropsUntilKeyframeTotal: Long = 0,
    /** Between two frames from the video source, before the network. A still picture makes long gaps. */
    val sourceFrameGapMs: DurationStats.Summary? = null,
    val touchDelayMs: DurationStats.Summary? = null,
    val thermalStatus: Int = 0,
    val link: String? = null,
    /** The Wi-Fi network that the phone itself uses, if any. */
    val phoneWifiBand: String? = null,
    /** Android has no public API for it. */
    val hotspotBand: String = "unavailable",
) {
    fun toJson(): JsonObject = TelemetryJson.json.encodeToJsonElement(this).jsonObject
}

object TelemetryJson {
    val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun event(
        event: String,
        detail: String? = null,
        data: JsonObject? = null,
        tsMs: Long = System.currentTimeMillis(),
    ): JsonObject = buildJsonObject {
        put("kind", "event")
        put("tsMs", tsMs)
        put("event", event)
        if (detail != null) put("detail", detail)
        if (data != null) put("data", data)
    }
}
