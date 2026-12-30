package com.tesmaps.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamStartTest {
    private val events = mutableListOf<String>()
    private var running = false
    private var wanted = true

    /** [meanwhile] is what happens while it waits for the page. */
    private fun connect(meanwhile: () -> Unit = {}) = runBlocking {
        StreamStart.afterConnect(
            lock = this@StreamStartTest,
            isRunning = { running },
            isWanted = { wanted },
            prepare = { events += "prepare" },
            start = { events += "start"; running = true },
            sleep = { events += "wait $it"; meanwhile() },
        )
    }

    @Test
    fun thePageStartsTheStreamFirst() {
        connect(meanwhile = { events += "page"; running = true })
        assertEquals(listOf("wait 500", "page", "prepare"), events)
    }

    @Test
    fun aPageWithoutAChoiceGetsAStreamToo() {
        connect()
        assertEquals(listOf("wait 500", "prepare", "start"), events)
    }

    @Test
    fun aReturningCarFindsTheStreamRunning() {
        running = true
        connect()
        assertEquals(listOf("prepare"), events)
    }

    @Test
    fun aCarThatLeftMeanwhileGetsNothing() {
        connect(meanwhile = { wanted = false })
        assertEquals(listOf("wait 500"), events)
    }
}
