package com.tesmaps.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebTransportBridgeTest {

    @Test
    fun unloadedNativeLibraryDegradesGracefullyWithoutCrashing() {
        val bridge = WebTransportBridge()
        assertFalse(WebTransportBridge.isNativeLoaded)
        assertFalse(bridge.isAvailable)

        var errorMsg: String? = null
        val handle = bridge.start(
            bindIp = "0.0.0.0",
            port = 4433,
            secret = "TESMAPS1",
            virtualIp = "9.9.0.1",
            callback = object : WebTransportBridge.NativeCallback {
                override fun onClientConnected(remoteAddr: String) = Unit
                override fun onClientDisconnected(reason: String) = Unit
                override fun onControlMessage(jsonUtf8: ByteArray) = Unit
                override fun onTouchEvent(touchBytes: ByteArray) = Unit
                override fun onServerError(message: String) {
                    errorMsg = message
                }
            },
        )
        assertEquals(0L, handle)
        assertTrue(errorMsg?.contains("libtesmaps_wt.so") == true)
        assertFalse(bridge.sendVideo(0L, byteArrayOf(1), true))
        assertFalse(bridge.sendAudio(0L, byteArrayOf(2)))
        assertFalse(bridge.sendControl(0L, byteArrayOf(3)))
        bridge.stop(0L)

        val certJson = bridge.getCertInfoJson("TESMAPS1", "9.9.0.1")
        assertTrue(certJson.contains("\"loaded\":false"))
        assertTrue(certJson.contains("9.9.0.1"))
    }

    @Test
    fun mockBackendDelegatesAllOperations() {
        var stoppedHandle = -1L
        var sentVideos = 0
        var sentAudios = 0
        var sentControls = 0
        val mockBackend = object : WebTransportBridge.Backend {
            override fun start(
                bindIp: String,
                port: Int,
                secret: String,
                virtualIp: String,
                callback: WebTransportBridge.NativeCallback,
            ): Long {
                callback.onClientConnected("192.168.43.10:55555")
                return 77L
            }

            override fun stop(handle: Long) {
                stoppedHandle = handle
            }

            override fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean {
                sentVideos++
                return handle == 77L && isKeyframe
            }

            override fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean {
                sentAudios++
                return handle == 77L
            }

            override fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean {
                sentControls++
                return handle == 77L
            }

            override fun getCertInfoJson(secret: String, virtualIp: String): String {
                return """{"loaded":true,"virtualIp":"$virtualIp"}"""
            }
        }

        val bridge = WebTransportBridge(backend = mockBackend)
        assertTrue(bridge.isAvailable)

        var connectedAddr: String? = null
        val handle = bridge.start(
            bindIp = "0.0.0.0",
            port = 4433,
            secret = "TESMAPS1",
            virtualIp = "9.9.0.1",
            callback = object : WebTransportBridge.NativeCallback {
                override fun onClientConnected(remoteAddr: String) {
                    connectedAddr = remoteAddr
                }
                override fun onClientDisconnected(reason: String) = Unit
                override fun onControlMessage(jsonUtf8: ByteArray) = Unit
                override fun onTouchEvent(touchBytes: ByteArray) = Unit
                override fun onServerError(message: String) = Unit
            },
        )
        assertEquals(77L, handle)
        assertEquals("192.168.43.10:55555", connectedAddr)
        assertTrue(bridge.sendVideo(handle, byteArrayOf(1, 2), true))
        assertTrue(bridge.sendAudio(handle, byteArrayOf(3, 4)))
        assertTrue(bridge.sendControl(handle, byteArrayOf(5, 6)))
        assertEquals(1, sentVideos)
        assertEquals(1, sentAudios)
        assertEquals(1, sentControls)

        bridge.stop(handle)
        assertEquals(77L, stoppedHandle)
    }

    /** The native library finds these methods by name, so R8 must not rename or remove any of them. */
    @Test
    fun shrinkingKeepsEveryCallbackThatTheNativeLibraryCalls() {
        val callbacks = WebTransportBridge.NativeCallback::class.java.methods
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }

        val rules = java.io.File("consumer-rules.pro").readText()

        assertTrue("onVideoDelivered" in callbacks)
        assertEquals(emptyList<String>(), callbacks.filterNot { "void $it(" in rules })
    }
}
