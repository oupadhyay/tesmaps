package com.tesmaps.app

import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoBoostTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun picksOnlyTheThreadsThatCarryVideo() {
        val names = mapOf(11 to "tesmaps-aap", 12 to "tesmaps-aap-mic", 13 to "tesmaps-wt", 14 to "tesmaps-wt", 15 to "main", 16 to "tesmaps-ws-writ")
        for ((id, name) in names) folder.newFolder(id.toString()).resolve("comm").writeText("$name\n")
        assertArrayEquals(intArrayOf(11, 13, 14, 16), VideoBoost.videoThreads(folder.root).sortedArray())
    }
}
