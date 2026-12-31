package com.tesmaps.app

import com.tesmaps.aap.AapMicrophone
import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapSessionOptions
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import javax.net.ssl.SSLContext

/** Verifies [Tuning] reaches [AapSession.options] and [QuickAck] obeys live toggles cleanly. */
class AndroidAutoSourceTest {
    private var tuning = Tuning()
    private val calls = mutableListOf<String>()

    private fun session(optionFactory: (Socket) -> QuickAck.Option = {
        object : QuickAck.Option {
            override fun set() { calls += "set" }
            override fun close() { calls += "close" }
        }
    }): AapSession {
        val microphone = object : AapMicrophone {
            override fun start(onPcm: (ByteArray) -> Unit) = false
            override fun stop(reason: String) = Unit
        }
        val source = AndroidAutoSource(
            identityDir = File("unused"),
            config = AapVideoConfig.fit(1080, 60, 16, 9),
            microphone = microphone,
            onStatus = { _, _ -> },
            onTouchSent = {},
            night = true,
            tuning = { tuning },
            quickAckOption = optionFactory,
        )
        val identity = HeadUnitIdentity::class.java.getDeclaredConstructor(SSLContext::class.java)
            .apply { isAccessible = true }.newInstance(SSLContext.getDefault())
        return source.newSession(identity, object : AapSession.Listener {
            override fun onStatus(message: String) = Unit
            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = Unit
            override fun onEnded(reason: String, byUser: Boolean) = Unit
        })
    }

    private fun AapSession.readOptions(): AapSessionOptions =
        AapSession::class.java.getDeclaredField("options").apply { isAccessible = true }.get(this) as AapSessionOptions

    @Test
    fun aapSessionInitFlagsReachSessionOptionsWith041DefaultsWhenOff() {
        val off = session().readOptions()
        assertFalse(off.flowControl)
        assertEquals(8, off.videoWindow)
        assertFalse(off.preferAes128)
        assertNotNull(off.readHook)

        tuning = Tuning(setOf(Flag.FLOW, Flag.AAP_WINDOW, Flag.AES128))
        val on = session().readOptions()
        assertTrue(on.flowControl)
        assertEquals(16, on.videoWindow)
        assertTrue(on.preferAes128)
    }

    @Test
    fun quickAcknowledgementsFollowTheSwitchLiveAfterEachRead() {
        val hook = session().readOptions().readHook!!.invoke(Socket())
        hook.afterRead()
        assertEquals("off by default", emptyList<String>(), calls)

        tuning = Tuning(setOf(Flag.QUICK_ACK))
        hook.afterRead()
        hook.afterRead()
        assertEquals(listOf("set", "set"), calls)

        tuning = Tuning()
        hook.afterRead()
        assertEquals(listOf("set", "set"), calls)

        tuning = Tuning(setOf(Flag.QUICK_ACK))
        hook.afterRead()
        hook.close()
        hook.afterRead()
        assertEquals(listOf("set", "set", "set", "close"), calls)
    }

    @Test
    fun quickAckDisablesItselfAfterFirstSocketError() {
        var attempts = 0
        tuning = Tuning(setOf(Flag.QUICK_ACK))
        val hook = session {
            object : QuickAck.Option {
                override fun set() {
                    attempts++
                    throw IllegalStateException("ENOPROTOOPT")
                }

                override fun close() = Unit
            }
        }.readOptions().readHook!!.invoke(Socket())

        hook.afterRead()
        hook.afterRead()
        hook.afterRead()
        assertEquals(1, attempts)
    }
}
