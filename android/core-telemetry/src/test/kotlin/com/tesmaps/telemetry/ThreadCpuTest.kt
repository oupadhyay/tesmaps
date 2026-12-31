package com.tesmaps.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ThreadCpuTest {
    @get:Rule val folder = TemporaryFolder()

    private fun task(id: Int, name: String, user: Int, system: Int) =
        File(folder.root, "$id").apply { mkdirs() }.resolve("stat")
            .writeText("$id ($name) S 1 2 3 4 5 6 7 8 9 10 $user $system 0 0 20 0\n")

    @Test
    fun countsOnlyTheTimeSinceTheLastCallAndAddsUpThreadsOfOneName() {
        val cpu = ThreadCpu(folder.root)
        task(1, "tesmaps-aap", 100, 20)
        task(2, "binder:77_1", 5, 5)
        task(3, "binder:77_2", 0, 1)
        assertEquals(mapOf("tesmaps-aap" to 1200L, "binder" to 110L), cpu.sinceLastCall())

        task(1, "tesmaps-aap", 130, 20)
        task(4, "Thread-9", 1, 1)
        assertEquals(mapOf("tesmaps-aap" to 300L, "Thread" to 20L), cpu.sinceLastCall())
    }

    @Test
    fun readsNamesWithSpacesAndBracketsAndRejectsMalformedLines() {
        assertEquals("Jit (x) thread pool" to 7L, ThreadCpu.parse("5 (Jit (x) thread pool) R 1 2 3 4 5 6 7 8 9 10 3 4 0"))
        assertNull(ThreadCpu.parse(""))
        assertNull(ThreadCpu.parse("5 () R 1 2 3 4 5 6 7 8 9 10 3 4 0"))
        assertNull(ThreadCpu.parse("5 (short) R 1 2"))
        assertNull(ThreadCpu.parse("5 (badnum) R 1 2 3 4 5 6 7 8 9 10 x 4 0"))
    }

    @Test
    fun keepsTheBusiestNames() {
        for (i in 1..5) task(i, "t".repeat(i), i, 0)
        assertEquals(listOf("ttttt", "tttt"), ThreadCpu(folder.root).sinceLastCall(top = 2).keys.toList())
    }
}
