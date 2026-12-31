package com.tesmaps.net

import org.junit.Assert.assertArrayEquals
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
        assertFalse(bridge.sendVideoSlice(0L, byteArrayOf(1, 2, 3), 0, 3, true))
        assertFalse(bridge.sendVideoSlice(1L, byteArrayOf(1, 2, 3), 0, 3, true))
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
        var lastVideoBytes: ByteArray? = null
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
                lastVideoBytes = frameBytes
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
        // Default Backend.sendVideoSlice delegates sliced range to sendVideo.
        assertTrue(bridge.sendVideoSlice(handle, byteArrayOf(9, 10, 11, 12, 13), 1, 3, true))
        assertArrayEquals(byteArrayOf(10, 11, 12), lastVideoBytes)
        assertTrue(bridge.sendAudio(handle, byteArrayOf(3, 4)))
        assertTrue(bridge.sendControl(handle, byteArrayOf(5, 6)))
        assertEquals(2, sentVideos)
        assertEquals(1, sentAudios)
        assertEquals(1, sentControls)

        bridge.stop(handle)
        assertEquals(77L, stoppedHandle)
    }

    @Test
    fun sendVideoSliceValidatesBoundsAndDelegatesDirectSliceToBackend() {
        var directCalls = 0
        var lastOffset = -1
        var lastLength = -1
        var lastKeyframe = false
        val backend = object : WebTransportBridge.Backend {
            override fun start(
                bindIp: String,
                port: Int,
                secret: String,
                virtualIp: String,
                callback: WebTransportBridge.NativeCallback,
            ): Long = 42L

            override fun stop(handle: Long) = Unit
            override fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean = false
            override fun sendVideoSlice(
                handle: Long,
                buffer: ByteArray,
                offset: Int,
                length: Int,
                isKeyframe: Boolean,
            ): Boolean {
                directCalls++
                lastOffset = offset
                lastLength = length
                lastKeyframe = isKeyframe
                return handle == 42L
            }

            override fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean = true
            override fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean = true
            override fun getCertInfoJson(secret: String, virtualIp: String): String = "{}"
        }

        val bridge = WebTransportBridge(backend = backend)
        val buf = ByteArray(16) { it.toByte() }

        // Valid slices
        assertTrue(bridge.sendVideoSlice(42L, buf, 4, 12, true))
        assertEquals(1, directCalls)
        assertEquals(4, lastOffset)
        assertEquals(12, lastLength)
        assertTrue(lastKeyframe)

        assertTrue(bridge.sendVideoSlice(42L, buf, 16, 0, false))
        assertEquals(2, directCalls)
        assertEquals(16, lastOffset)
        assertEquals(0, lastLength)
        assertFalse(lastKeyframe)

        // Invalid slices must return false without invoking backend
        assertFalse(bridge.sendVideoSlice(0L, buf, 0, 4, true))
        assertFalse(bridge.sendVideoSlice(42L, buf, -1, 4, true))
        assertFalse(bridge.sendVideoSlice(42L, buf, 0, -1, true))
        assertFalse(bridge.sendVideoSlice(42L, buf, 17, 0, true))
        assertFalse(bridge.sendVideoSlice(42L, buf, 10, 7, true))
        assertFalse(bridge.sendVideoSlice(42L, buf, Int.MAX_VALUE, 1, true))
        assertEquals(2, directCalls)
    }

    @Test
    fun congestionModeCodesAndDefaultNetworkOptionsMatch041() {
        assertEquals(0, WebTransportBridge.CongestionMode.CUBIC.code)
        assertEquals("cubic", WebTransportBridge.CongestionMode.CUBIC.id)
        assertEquals(1, WebTransportBridge.CongestionMode.BBR.code)
        assertEquals("bbr", WebTransportBridge.CongestionMode.BBR.id)
        assertEquals(2, WebTransportBridge.CongestionMode.HOTSPOT.code)
        assertEquals("hotspot", WebTransportBridge.CongestionMode.HOTSPOT.id)

        assertEquals(WebTransportBridge.CongestionMode.CUBIC, WebTransportBridge.CongestionMode.fromCode(0))
        assertEquals(WebTransportBridge.CongestionMode.BBR, WebTransportBridge.CongestionMode.fromCode(1))
        assertEquals(WebTransportBridge.CongestionMode.HOTSPOT, WebTransportBridge.CongestionMode.fromCode(2))
        assertEquals(WebTransportBridge.CongestionMode.CUBIC, WebTransportBridge.CongestionMode.fromCode(-1))
        assertEquals(WebTransportBridge.CongestionMode.CUBIC, WebTransportBridge.CongestionMode.fromCode(99))

        val defaults = WebTransportBridge.NetworkOptions()
        assertEquals(WebTransportBridge.CongestionMode.CUBIC, defaults.congestionMode)
        assertFalse(defaults.longQueue)
        assertFalse(defaults.datagramTouch)
    }

    @Test
    fun setOptionsDelegatesToBackendAndDegradesGracefullyWithoutNativeLib() {
        // Without native lib, setOptions must be a safe no-op.
        val unloadedBridge = WebTransportBridge()
        unloadedBridge.setOptions(
            WebTransportBridge.NetworkOptions(
                congestionMode = WebTransportBridge.CongestionMode.HOTSPOT,
                longQueue = true,
                datagramTouch = true,
            ),
        )

        val recorded = mutableListOf<WebTransportBridge.NetworkOptions>()
        val backend = object : WebTransportBridge.Backend {
            override fun start(
                bindIp: String,
                port: Int,
                secret: String,
                virtualIp: String,
                callback: WebTransportBridge.NativeCallback,
            ): Long = 1L

            override fun stop(handle: Long) = Unit
            override fun setOptions(options: WebTransportBridge.NetworkOptions) {
                recorded.add(options)
            }

            override fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean = true
            override fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean = true
            override fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean = true
            override fun getCertInfoJson(secret: String, virtualIp: String): String = "{}"
        }

        val bridge = WebTransportBridge(backend = backend)
        val cases = listOf(
            WebTransportBridge.NetworkOptions(),
            WebTransportBridge.NetworkOptions(WebTransportBridge.CongestionMode.BBR, longQueue = true, datagramTouch = true),
            WebTransportBridge.NetworkOptions(WebTransportBridge.CongestionMode.HOTSPOT, longQueue = true, datagramTouch = false),
        )
        cases.forEach { bridge.setOptions(it) }
        assertEquals(cases, recorded)
    }

    @Test
    fun nativeCallbackOnVideoDeliveredSupportsDefaultNoopAndOverrides() {
        var deliveredTotal = 0
        val defaultCallback = object : WebTransportBridge.NativeCallback {
            override fun onClientConnected(remoteAddr: String) = Unit
            override fun onClientDisconnected(reason: String) = Unit
            override fun onControlMessage(jsonUtf8: ByteArray) = Unit
            override fun onTouchEvent(touchBytes: ByteArray) = Unit
            override fun onServerError(message: String) = Unit
        }
        // Default method must be callable without crashing.
        defaultCallback.onVideoDelivered(5)

        val trackingBackend = object : WebTransportBridge.Backend {
            override fun start(
                bindIp: String,
                port: Int,
                secret: String,
                virtualIp: String,
                callback: WebTransportBridge.NativeCallback,
            ): Long {
                callback.onVideoDelivered(3)
                callback.onVideoDelivered(4)
                return 9L
            }

            override fun stop(handle: Long) = Unit
            override fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean = true
            override fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean = true
            override fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean = true
            override fun getCertInfoJson(secret: String, virtualIp: String): String = "{}"
        }

        val bridge = WebTransportBridge(backend = trackingBackend)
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
                override fun onServerError(message: String) = Unit
                override fun onVideoDelivered(frames: Int) {
                    deliveredTotal += frames
                }
            },
        )
        assertEquals(9L, handle)
        assertEquals(7, deliveredTotal)
    }
}
