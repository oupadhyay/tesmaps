package com.tesmaps.telemetry

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Reduces the lines of one session to one line. Reads files of older versions too, without the numbers they lack. */
class SessionSummary {
    /** A page counts from zero after a reload, so add up the steps. */
    private class Total {
        private var last: Long? = null
        var sum = 0L
            private set

        fun update(value: Long) {
            // The first report may count frames of an earlier session.
            sum += last?.let { if (value >= it) value - it else value } ?: 0
            last = value
        }
    }

    private var appVersion: String? = null
    private var pageSeconds = 0
    private val received = Total()
    private val drawn = Total()
    private val freezes = Total()
    private var hasTotals = false
    private var receivedByRate = 0.0
    private var drawnByRate = 0.0
    private val rtts = ArrayList<Double>()
    private val fps = ArrayList<Double>()
    private val links = sortedSetOf<String>()
    private var phoneDrops = 0L
    private var maxThermal: Long? = null
    private var voiceInputs = 0

    /** False if nothing happened that is worth a summary. */
    val hasPageData: Boolean get() = pageSeconds > 0

    fun add(line: JsonObject) {
        when (line.text("kind")) {
            "sample" -> {
                line.number("videoFramesDroppedTotal")?.let { phoneDrops = maxOf(phoneDrops, it.toLong()) }
                line.number("thermalStatus")?.let { maxThermal = maxOf(maxThermal ?: 0, it.toLong()) }
            }
            "event" -> when (line.text("event")) {
                "session_start" -> appVersion = (line["data"] as? JsonObject)?.text("appVersion")
                "browser_telemetry" -> (line["data"] as? JsonObject)?.let(::addPageReport)
                "voice_start" -> voiceInputs++
            }
        }
    }

    private fun addPageReport(data: JsonObject) {
        pageSeconds++
        data.text("link")?.let(links::add)
        data.number("rttMs")?.let(rtts::add)
        val rx = data.number("rxFps") ?: 0.0
        val render = data.number("renderFps") ?: 0.0
        receivedByRate += rx
        drawnByRate += render
        // Android Auto sends nothing for a still picture. Those seconds say nothing about smoothness.
        if (rx > 0) fps += render
        val rxTotal = (data["rxTotal"] as? JsonPrimitive)?.longOrNull ?: return
        hasTotals = true
        received.update(rxTotal)
        drawn.update(data.number("drawnTotal")?.toLong() ?: 0)
        freezes.update(data.number("freezes")?.toLong() ?: 0)
    }

    fun toJson(tsMs: Long, partial: Boolean = false): JsonObject {
        val rx = if (hasTotals) received.sum else receivedByRate.toLong()
        val shown = if (hasTotals) drawn.sum else drawnByRate.toLong()
        val sortedRtts = rtts.sorted()
        return buildJsonObject {
            put("kind", "session_summary")
            put("tsMs", tsMs)
            if (partial) put("partial", true)
            put("appVersion", appVersion)
            put("pageSeconds", pageSeconds)
            put("link", links.joinToString("+").ifEmpty { null })
            put("framesReceived", rx)
            put("framesDrawn", shown)
            put("notDrawnPct", if (rx > 0) DurationStats.round1((rx - shown).coerceAtLeast(0) * 100.0 / rx) else null)
            put("freezes", if (hasTotals) freezes.sum else null)
            put("rttP50Ms", sortedRtts.takeIf { it.isNotEmpty() }?.let { DurationStats.percentile(it, 50) })
            put("rttP95Ms", sortedRtts.takeIf { it.isNotEmpty() }?.let { DurationStats.percentile(it, 95) })
            put("medianFps", fps.takeIf { it.isNotEmpty() }?.let { DurationStats.percentile(it.sorted(), 50) })
            put("phoneDrops", phoneDrops)
            put("maxThermalStatus", maxThermal)
            put("voiceInputs", voiceInputs)
        }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull
}
