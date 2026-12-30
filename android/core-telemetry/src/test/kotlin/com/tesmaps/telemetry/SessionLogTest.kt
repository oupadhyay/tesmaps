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
    fun durationStatsStartAgainAfterEachRead() {
        val stats = DurationStats(capacity = 100)
        assertEquals(null, stats.drain())
        for (i in 1..100) stats.add(i.toDouble())
        assertEquals(DurationStats.Summary(100, 50.0, 95.0, 100.0), stats.drain())
        assertEquals(null, stats.drain())
        stats.mark(1_000_000); stats.mark(18_000_000)
        assertEquals(17.0, stats.drain()!!.max, 0.01)
    }

    @Test
    fun durationStatsWrapsRingBufferCleanlyAcrossDrains() {
        val stats = DurationStats(capacity = 4)
        for (i in 1..6) stats.add(i.toDouble() * 10.0) // Keeps 30, 40, 50, 60 (count = 6)
        val first = stats.drain()!!
        assertEquals(6, first.count)
        assertEquals(40.0, first.p50, 0.01)
        assertEquals(60.0, first.p95, 0.01)
        assertEquals(60.0, first.max, 0.01)
        stats.add(5.0)
        stats.add(15.0)
        val second = stats.drain()!!
        assertEquals(2, second.count)
        assertEquals(5.0, second.p50, 0.01)
        assertEquals(15.0, second.max, 0.01)

        // Verify in-place introsort matches Arrays.sort on random, reversed, and duplicate-heavy inputs.
        val rng = java.util.Random(42)
        for (size in listOf(0, 1, 2, 17, 64, 300, 1024)) {
            val random = DoubleArray(size) { rng.nextDouble() * 100.0 }
            val expected = random.copyOf().apply { sort() }
            DurationStats.sortInPlace(random, size)
            assertTrue("random size=$size mismatch", expected.contentEquals(random))

            val reversed = DoubleArray(size) { (size - it).toDouble() }
            val expectedRev = reversed.copyOf().apply { sort() }
            DurationStats.sortInPlace(reversed, size)
            assertTrue("reversed size=$size mismatch", expectedRev.contentEquals(reversed))

            val dups = DoubleArray(size) { (rng.nextInt(5)).toDouble() }
            val expectedDups = dups.copyOf().apply { sort() }
            DurationStats.sortInPlace(dups, size)
            assertTrue("dups size=$size mismatch", expectedDups.contentEquals(dups))
        }
    }

    @Test
    fun privacyFilterPreservesCleanObjectsAndRedactsAllEdgeCases() {
        val filter = PrivacyFilter { listOf("TESMAPS1", "   ", "SecRet99") }

        // Clean event must return identical JsonObject instance (zero rebuild allocation).
        val clean = TelemetryJson.event(
            "browser_telemetry",
            data = buildJsonObject {
                put("codec", "avc1.420020")
                put("link", "udp")
                put("version", "0.4.1")
                put("clock", "21:15:23")
                put("ellipsis", "waiting... still waiting")
                put("userAgent", "Chrome/155.0.0.0 Safari/537.36")
            },
        )
        assertTrue(filter.clean(clean) === clean)

        // Dirty edge cases: IPv4, IPv4-mapped IPv6, compressed IPv6 (::, ::1, fe80::...), full IPv6, MAC, secrets (mixed case), array elements, private keys.
        val dirty = buildJsonObject {
            put("ipv4", "peer 10.0.0.1 and 192.168.1.254:4433")
            put("mapped", "addr ::ffff:10.0.0.7 ok")
            put("v6short", "loop ::1 and bare :: end")
            put("v6full", "full 2001:0db8:85a3:0000:0000:8a2e:0370:7334 ok")
            put("mac", "hw aa:bb:cc:dd:ee:ff done")
            put("secretCase", "token tesmaps1 and secret99")
            put("userAgent", "Chrome/155.0.0.0 with tesmaps1")
            put("keepTime", "at 21:15:23 in 0.3.0")
            put("host", "192.168.0.1")
            put("ssid", "MyHomeWifi")
            put("arr", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("clean"))
                add(kotlinx.serialization.json.JsonPrimitive("leak 10.20.30.40"))
            })
        }
        val out = filter.clean(dirty).toString()
        for (bad in listOf("10.0.0.1", "192.168", "10.0.0.7", "::1", "::", "2001:0db8", "aa:bb", "tesmaps1", "secret99", "MyHomeWifi", "10.20.30.40")) {
            assertFalse("$bad leaked in $out", out.contains(bad, ignoreCase = true))
        }
        assertTrue(out.contains("Chrome/155.0.0.0"))
        assertTrue(out.contains("at 21:15:23 in 0.3.0"))
        assertTrue(out.contains("[code]"))
        assertTrue(out.contains("[address]"))
        assertFalse(out.contains("\"host\""))
        assertFalse(out.contains("\"ssid\""))
    }

    @Test
    fun sessionLogBatchesDiskFlushesAt10SecondCadence() {
        val log = log()
        log.start()
        for (i in 0 until 3600) {
            clock += 1_000L
            log.append(page(rx = i * 60, drawn = i * 60))
        }
        log.stop()
        log.flush()
        // 3600 1-Hz events over 1 hour should flush ~361 times (every 10s + final close), >=9.5x fewer than 3600.
        assertTrue("Expected <= 370 flushes, got ${log.diskFlushCount.get()}", log.diskFlushCount.get() <= 370L)
        assertTrue("Expected >= 350 flushes, got ${log.diskFlushCount.get()}", log.diskFlushCount.get() >= 350L)
        assertEquals(3601, lines(files().single()).size)
        assertTrue(errors.isEmpty())

        // Verify custom zero-alloc UTF-8 JSON serializer matches kotlinx.serialization.json byte-for-byte.
        val tricky = buildJsonObject {
            put("quote", "a\"b\\c\nd\te\r\u0008\u000C\u0001")
            put("unicode", "café 🚗 Zürich")
            put("num", 42.5)
            put("bool", true)
            put("nested", buildJsonObject { put("k", "v") })
            put("arr", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive(1))
                add(kotlinx.serialization.json.JsonPrimitive("x\"y"))
            })
        }
        val sb = StringBuilder()
        SessionLog.appendJsonElement(sb, tricky)
        assertEquals(tricky.toString(), sb.toString())
    }

    @Test
    fun privacyFilterRedactsUnicodeCaseFoldsOfSecrets() {
        // Kelvin sign (\u212A -> K), long s (\u017F -> s), dotted capital I (\u0130 -> I) all fold to ASCII under JVM ignoreCase.
        val singleK = PrivacyFilter { listOf("KTEST123") }
        val kelvinEvent = buildJsonObject {
            put("a", "leak \u212Atest123 ok")
            put("b", "café 10.0.0.9 ok")
        }
        val cleanedK = singleK.clean(kelvinEvent).toString()
        assertFalse("Kelvin fold bypassed redaction: $cleanedK", cleanedK.contains("\u212A"))
        assertTrue(cleanedK.contains("[code]"))
        assertFalse("IPv4 after non-ASCII bypassed redaction: $cleanedK", cleanedK.contains("10.0.0.9"))
        assertTrue(cleanedK.contains("[address]"))

        val singleS = PrivacyFilter { listOf("SECRET99") }
        val longSEvent = buildJsonObject { put("s", "token \u017Fecret99 end") }
        val cleanedS = singleS.clean(longSEvent).toString()
        assertFalse("Long-s fold bypassed redaction: $cleanedS", cleanedS.contains("\u017F"))
        assertTrue(cleanedS.contains("[code]"))

        val singleI = PrivacyFilter { listOf("INFO4321") }
        val dottedIEvent = buildJsonObject { put("i", "val \u0130nfo4321 end") }
        val cleanedI = singleI.clean(dottedIEvent).toString()
        assertFalse("Dotted-I fold bypassed redaction: $cleanedI", cleanedI.contains("\u0130"))
        assertTrue(cleanedI.contains("[code]"))

        val multi = PrivacyFilter { listOf("KTEST123", "INFO4321", "SECRET99") }
        val multiEvent = buildJsonObject {
            put("all", "\u212Atest123 \u0130nfo4321 \u017Fecret99")
        }
        val cleanedMulti = multi.clean(multiEvent).toString()
        assertFalse(cleanedMulti.contains("\u212A"))
        assertFalse(cleanedMulti.contains("\u0130"))
        assertFalse(cleanedMulti.contains("\u017F"))
        assertEquals(3, "[code]".toRegex(RegexOption.LITERAL).findAll(cleanedMulti).count())
    }

    @Test
    fun sessionLogFlushesBufferedBytesImmediatelyUponReachingMaxFileBytes() {
        val log = log(maxBytes = 300)
        log.start()
        // Append events within the same second (never hitting the 10s flush timer) until cap is exceeded.
        repeat(10) { i -> log.append(page(rx = i * 60, drawn = i * 60)) }
        // Without calling flush() or stop() and without advancing clock by 10s, hitting maxFileBytes
        // must flush buffered bytes to disk automatically.
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline && log.diskFlushCount.get() == 0L) {
            Thread.sleep(5)
        }
        assertTrue("Expected automatic flush upon hitting maxFileBytes", log.diskFlushCount.get() >= 1L)
        val file = files().single()
        assertTrue("Expected flushed content on disk at cap, length=${file.length()}", file.length() >= 300)
        log.stop()
        log.flush()
    }
}
