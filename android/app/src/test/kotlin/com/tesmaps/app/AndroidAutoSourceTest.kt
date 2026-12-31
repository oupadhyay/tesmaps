package com.tesmaps.app

import com.tesmaps.aap.AapMicrophone
import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.Socket
import javax.net.ssl.SSLContext

/** Whether [Tuning] reaches the session. The session keeps its parameters private, so the test reads them by name. */
class AndroidAutoSourceTest {
    private var tuning = Tuning()
    private val calls = mutableListOf<String>()

    private fun session(): AapSession {
        val microphone = object : AapMicrophone {
            override fun start(onPcm: (ByteArray) -> Unit) = false
            override fun stop(reason: String) = Unit
        }
        val option = object : QuickAck.Option {
            override fun set() { calls += "set" }
            override fun close() { calls += "close" }
        }
        val source = AndroidAutoSource(
            File("unused"), AapVideoConfig.fit(1080, 60, 16, 9), microphone,
            onEncodedWireFrame = { _, _, _ -> }, onStatus = { _, _ -> }, onTouchSent = {},
            night = true, tuning = { tuning }, quickAckOption = { option },
        )
        val identity = HeadUnitIdentity::class.java.getDeclaredConstructor(SSLContext::class.java)
            .apply { isAccessible = true }.newInstance(SSLContext.getDefault())
        return source.newSession(identity, object : AapSession.Listener {
            override fun onStatus(message: String) = Unit
            override fun onEnded(reason: String, byUser: Boolean) = Unit
        })
    }

    private fun AapSession.read(field: String): Any? =
        AapSession::class.java.getDeclaredField(field).apply { isAccessible = true }.get(this)

    @Test
    fun flowControlReachesTheSession() {
        assertEquals(false, session().read("flowControl"))
        tuning = Tuning(setOf(Flag.FLOW))
        assertEquals(true, session().read("flowControl"))
    }

    @Test
    fun quickAcknowledgementsFollowTheSwitchAfterEachRead() {
        @Suppress("UNCHECKED_CAST")
        val hook = (session().read("readHook") as (Socket) -> AapSession.ReadHook)(Socket())
        hook.afterRead()
        assertEquals("off by default", emptyList<String>(), calls)
        tuning = Tuning(setOf(Flag.QUICK_ACK))
        hook.afterRead(); hook.afterRead()
        assertEquals(listOf("set", "set"), calls)
        tuning = Tuning()
        hook.afterRead()
        tuning = Tuning(setOf(Flag.QUICK_ACK))
        hook.afterRead(); hook.close(); hook.afterRead()
        assertEquals(listOf("set", "set", "set", "close"), calls)
    }
}
