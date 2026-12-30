package com.tesmaps.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionLogTest {
    @get:Rule val folder = TemporaryFolder()

    private val code = "TESTCODE"
    private var clock = 1_800_000_000_000L
    private val errors = mutableListOf<Throwable>()

    private fun log(maxBytes: Long = 1_000_000) =
        SessionLog(folder.root, PrivacyFilter { listOf(code) }, { clock }, maxBytes) { errors += it }

    private fun files() = folder.root.listFiles()!!.sortedBy { it.name }
    private fun lines(file: File) = file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    private fun JsonObject.raw(key: String) = this[key].toString()

    private fun page(rx: Int, drawn: Int, freezes: Int = 0, rtt: Double = 16.0, rxFps: Double = 60.0, fps: Double = 58.0) =
        TelemetryJson.event("browser_telemetry", data = buildJsonObject {
            put("rxTotal", rx); put("drawnTotal", drawn); put("freezes", freezes)
            put("rttMs", rtt); put("rxFps", rxFps); put("renderFps", fps); put("link", "udp")
        })

    @Test
    fun privateDataNeverReachesTheFile() {
        val log = log()
        log.start()
        log.append(TelemetryJson.event("client_connected", "wt /192.168.43.17:51234 with $code"))
        log.append(TelemetryJson.event("e", "from [fe80::1ff:fe23:4567:890a]:4433 or ::1 or ::ffff:10.0.0.7, mac 02:00:5e:10:00:ff"))
        log.append(TelemetryJson.event("hello", data = buildJsonObject {
            put("userAgent", "Chrome/155.0.0.0"); put("linkDetail", "Connected (169.254.77.1:4433)"); put("deviceName", "Sam's car")
            put("lastTouchXNorm", 5)
        }))
        log.append(TelemetryJson.event("time", "at 21:15:23 in 0.3.0"))
        log.stop(); log.flush()
        val text = files().single().readText()
        for (secret in listOf("192.168", "169.254", "10.0.0.7", "fe80", "890a", "::", "5e:10", code, "Sam", "lastTouch")) {
            assertFalse("$secret in $text", text.contains(secret))
        }
        assertTrue(text.contains("Chrome/155.0.0.0"))
        assertTrue(text.contains("at 21:15:23 in 0.3.0"))
    }

    @Test
    fun aSessionEndsWithItsSummary() {
        val log = log()
        log.start()
        log.append(TelemetryJson.event("session_start", data = buildJsonObject { put("appVersion", "1.2.3") }))
        log.append(page(rx = 1000, drawn = 900, freezes = 3)) // Counted before this session.
        log.append(page(rx = 1060, drawn = 957, freezes = 4, rtt = 20.0))
        log.append(page(rx = 40, drawn = 40, rtt = 300.0)) // The page was reloaded.
        log.append(page(rx = 40, drawn = 40, rxFps = 0.0, fps = 0.0)) // Still picture.
        log.append(TelemetryJson.event("voice_start"))
        log.stop(); log.flush()
        val summary = lines(files().single()).last()
        assertEquals("\"session_summary\"", summary.raw("kind"))
        assertEquals("\"1.2.3\"", summary.raw("appVersion"))
        assertEquals("100", summary.raw("framesReceived"))
        assertEquals("97", summary.raw("framesDrawn"))
        assertEquals("3.0", summary.raw("notDrawnPct"))
        assertEquals("1", summary.raw("freezes"))
        assertEquals("16.0", summary.raw("rttP50Ms"))
        assertEquals("300.0", summary.raw("rttP95Ms"))
        assertEquals("58.0", summary.raw("medianFps"))
        assertEquals("1", summary.raw("voiceInputs"))
        assertTrue(errors.isEmpty())
    }

    @Test
    fun keepsTheLast20Sessions() {
        val log = log()
        repeat(23) { log.start(); clock += 1000 }
        log.stop(); log.flush()
        assertEquals(20, files().size)
        assertEquals("tesmaps-session-20270115-080022.jsonl", files().last().name)
    }

    @Test
    fun aSessionThatWasCutOffGetsItsSummaryAtTheNextStart() {
        val first = log()
        first.start()
        first.append(page(10, 10)); first.append(page(70, 40))
        first.fileForExport() // Adds a summary up to now, which must not count as the final one.
        first.append(page(130, 100))
        first.flush()
        clock += 1000
        log().run { start(); flush() }
        val last = lines(files().first()).last()
        assertFalse("partial" in last)
        assertEquals("120", last.raw("framesReceived"))
        assertEquals("25.0", last.raw("notDrawnPct"))
    }

    @Test
    fun cleansFilesOfOlderVersionsAndKeepsTheirNumbers() {
        folder.newFile("tesmaps-phase0-20261224-051405.jsonl").writeText(
            """
            {"kind":"event","tsMs":1,"event":"client_connected","detail":"wt 192.168.43.17:5000"}
            {"kind":"event","tsMs":2,"event":"browser_telemetry","data":{"linkDetail":"Connected (169.254.77.1:4433)","rttMs":16,"rxFps":60,"renderFps":45}}
            {"kind":"sample","tsMs":3,"videoSentFps":52,"lastTouchXNorm":123,"videoFramesDroppedTotal":38,"browserTelemetry":{"rxFps":60}}
            {"kind":"sam
            """.trimIndent(),
        )
        log().run { start(); flush() }
        val cleaned = files().first()
        assertEquals("tesmaps-session-20261224-051405.jsonl", cleaned.name)
        assertEquals(2, files().size)
        val text = cleaned.readText()
        for (secret in listOf("192.168", "169.254", "lastTouch")) assertFalse(text.contains(secret))
        assertTrue(text.contains("\"videoSentFps\":52"))
        assertEquals("25.0", lines(cleaned).last().raw("notDrawnPct"))
        assertEquals("38", lines(cleaned).last().raw("phoneDrops"))
        assertTrue(errors.isEmpty())
    }

    @Test
    fun aFullFileStillGetsACompleteSummary() {
        val log = log(maxBytes = 500)
        log.start()
        for (i in 0..50) log.append(page(rx = i * 60, drawn = i * 60))
        log.stop(); log.flush()
        assertTrue(files().single().length() < 1500)
        assertEquals("3000", lines(files().single()).last().raw("framesReceived"))
    }

    @Test
    fun routineLinesWaitForTheNextBatchOrTheNextUrgentLine() {
        val log = SessionLog(folder.root, PrivacyFilter(), { clock }, batchMs = 300) { errors += it }
        log.start(); log.flush()
        log.append(page(1, 1)); log.append(page(2, 2))
        assertEquals(0, files().single().length())
        Thread.sleep(600)
        assertEquals(2, lines(files().single()).size)

        log.append(page(3, 3))
        log.append(TelemetryJson.event("client_disconnected"), urgent = true)
        Thread.sleep(150) // Less than a batch.
        assertEquals(4, lines(files().single()).size)
        assertEquals("\"client_disconnected\"", lines(files().single()).last().raw("event"))
        assertTrue(errors.isEmpty())
    }

    @Test
    fun linesAroundAQuickRestartGoToTheirOwnSession() {
        val log = log()
        log.start(); log.append(page(1, 1)); log.stop()
        clock += 1000
        log.start(); log.append(TelemetryJson.event("session_start")); log.stop(); log.flush()
        assertEquals(listOf(2, 2), files().map { lines(it).size })
        assertEquals("\"session_start\"", lines(files().last()).first().raw("event"))
    }

    @Test
    fun aLineWithoutPrivateDataIsNotCopied() {
        val filter = PrivacyFilter { listOf(code) }
        val clean = page(10, 10)
        assertTrue(filter.clean(clean) === clean)
        val nested = TelemetryJson.event("e", data = buildJsonObject { put("ssid", "home"); put("text", "a $code b"); put("n", 5) })
        assertEquals("""{"text":"a [code] b","n":5}""", filter.clean(nested).raw("data"))
        assertEquals("home", (nested["data"] as JsonObject)["ssid"]!!.toString().trim('"')) // The original stays as it was.
    }

    @Test
    fun durationStatsStartAgainAfterEachRead() {
        val stats = DurationStats(capacity = 100)
        assertEquals(null, stats.drain())
        for (i in 1..100) stats.add(i.toDouble())
        assertEquals(DurationStats.Summary(100, 50.0, 95.0, 100.0), stats.drain())
        assertEquals(null, stats.drain())
        stats.mark(1_000_000); stats.mark(18_000_000)
        assertEquals(17.0, stats.drain()!!.max, 0.01)
    }
}
