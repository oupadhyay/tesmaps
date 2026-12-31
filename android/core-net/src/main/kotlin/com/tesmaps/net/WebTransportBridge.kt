package com.tesmaps.net

import androidx.annotation.Keep

/**
 * JNI bridge to the native Rust `wtransport` WebTransport (HTTP/3 + QUIC) server (`libtesmaps_wt.so`).
 *
 * Gracefully degrades when `libtesmaps_wt.so` is absent (e.g., JVM unit tests or pre-Rust builds)
 * and supports injecting a [Backend] for deterministic JVM testing.
 */
@Keep
class WebTransportBridge(
    private val backend: Backend? = null,
) {

    enum class CongestionMode(val code: Int, val id: String) {
        /** Stock quinn CUBIC + default UDP buffers (0.4.1 behavior). */
        CUBIC(0, "cubic"),
        /** Custom TesmapsBbr congestion controller + UDP socket tuning. */
        BBR(1, "bbr"),
        /** Hotspot pause-tolerant controller + 128 KB in-QUIC video cap + silence probes. */
        HOTSPOT(2, "hotspot");

        companion object {
            fun fromCode(code: Int): CongestionMode = entries.firstOrNull { it.code == code } ?: CUBIC
        }
    }

    /** Behavioral network flags for QUIC transport; defaults match 0.4.1 exactly. */
    data class NetworkOptions(
        val congestionMode: CongestionMode = CongestionMode.CUBIC,
        val longQueue: Boolean = false,
        val datagramTouch: Boolean = false,
    )

    @Keep
    interface NativeCallback : ClientCallback {
        fun onServerError(message: String)

        /**
         * Reports that [frames] more accepted video frames have left the phone (ACKed or evicted),
         * used by optional AAP delivery flow control (`Flag.FLOW`).
         */
        fun onVideoDelivered(frames: Int) {}
    }

    interface Backend {
        fun start(
            bindIp: String,
            port: Int,
            secret: String,
            virtualIp: String,
            callback: NativeCallback,
        ): Long

        fun stop(handle: Long)
        fun setOptions(options: NetworkOptions) {}
        fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean
        fun sendVideoSlice(
            handle: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
            isKeyframe: Boolean,
        ): Boolean = sendVideo(handle, buffer.copyOfRange(offset, offset + length), isKeyframe)
        fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean
        fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean
        fun getCertInfoJson(secret: String, virtualIp: String): String
    }

    // Exact JNI entry points exported by libtesmaps_wt.so
    external fun nativeStart(
        bindIp: String,
        port: Int,
        secret: String,
        virtualIp: String,
        callback: NativeCallback,
    ): Long

    external fun nativeStop(handle: Long)
    external fun nativeSetOptions(congestionMode: Int, longQueue: Boolean, datagramTouch: Boolean)
    external fun nativeSendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean
    external fun nativeSendVideoSlice(
        handle: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        isKeyframe: Boolean,
    ): Boolean
    external fun nativeSendAudio(handle: Long, frameBytes: ByteArray): Boolean
    external fun nativeSendControl(handle: Long, jsonUtf8: ByteArray): Boolean
    external fun nativeGetCertInfoJson(secret: String, virtualIp: String): String

    val isAvailable: Boolean
        get() = backend != null || isNativeLoaded

    fun start(
        bindIp: String,
        port: Int,
        secret: String,
        virtualIp: String,
        callback: NativeCallback,
    ): Long {
        if (backend != null) {
            return backend.start(bindIp, port, secret, virtualIp, callback)
        }
        if (!isNativeLoaded) {
            callback.onServerError(
                "libtesmaps_wt.so not loaded (${nativeLoadError ?: "native library not packaged"})"
            )
            return 0L
        }
        return try {
            nativeStart(bindIp, port, secret, virtualIp, callback)
        } catch (t: UnsatisfiedLinkError) {
            callback.onServerError("JNI nativeStart failed: ${t.message}")
            0L
        }
    }

    fun stop(handle: Long) {
        if (handle == 0L) return
        if (backend != null) {
            backend.stop(handle)
            return
        }
        if (!isNativeLoaded) return
        try {
            nativeStop(handle)
        } catch (_: UnsatisfiedLinkError) {
            // Safe no-op if native library is missing.
        }
    }

    /**
     * Configures behavioral QUIC options applied to new client connections (and preserved across server restarts).
     * Gracefully degrades if an older native library without `nativeSetOptions` is loaded.
     */
    fun setOptions(options: NetworkOptions) {
        if (backend != null) {
            backend.setOptions(options)
            return
        }
        if (!isNativeLoaded || !optionsEntryAvailable) return
        try {
            nativeSetOptions(options.congestionMode.code, options.longQueue, options.datagramTouch)
        } catch (_: UnsatisfiedLinkError) {
            optionsEntryAvailable = false
        }
    }

    fun sendVideo(handle: Long, frameBytes: ByteArray, isKeyframe: Boolean): Boolean {
        if (handle == 0L) return false
        if (backend != null) {
            return backend.sendVideo(handle, frameBytes, isKeyframe)
        }
        if (!isNativeLoaded) return false
        return try {
            nativeSendVideo(handle, frameBytes, isKeyframe)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Zero-copy slice send: passes a reusable [buffer] slice directly to JNI without allocating a frame ByteArray.
     * Gracefully falls back to [sendVideo] if an older native library without `nativeSendVideoSlice` is loaded.
     */
    fun sendVideoSlice(
        handle: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        isKeyframe: Boolean,
    ): Boolean {
        if (handle == 0L) return false
        if (offset < 0 || length < 0 || offset > buffer.size || length > buffer.size - offset) {
            return false
        }
        if (backend != null) {
            return backend.sendVideoSlice(handle, buffer, offset, length, isKeyframe)
        }
        if (!isNativeLoaded) return false
        if (sliceEntryAvailable) {
            try {
                return nativeSendVideoSlice(handle, buffer, offset, length, isKeyframe)
            } catch (_: UnsatisfiedLinkError) {
                sliceEntryAvailable = false
            }
        }
        return sendVideo(handle, buffer.copyOfRange(offset, offset + length), isKeyframe)
    }

    fun sendAudio(handle: Long, frameBytes: ByteArray): Boolean {
        if (handle == 0L) return false
        if (backend != null) {
            return backend.sendAudio(handle, frameBytes)
        }
        if (!isNativeLoaded) return false
        return try {
            nativeSendAudio(handle, frameBytes)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun sendControl(handle: Long, jsonUtf8: ByteArray): Boolean {
        if (handle == 0L) return false
        if (backend != null) {
            return backend.sendControl(handle, jsonUtf8)
        }
        if (!isNativeLoaded) return false
        return try {
            nativeSendControl(handle, jsonUtf8)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun getCertInfoJson(secret: String, virtualIp: String): String {
        if (backend != null) {
            return backend.getCertInfoJson(secret, virtualIp)
        }
        if (!isNativeLoaded) {
            val escapedError = (nativeLoadError ?: "libtesmaps_wt.so not packaged")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
            return """{"loaded":false,"virtualIp":"$virtualIp","error":"$escapedError"}"""
        }
        return try {
            nativeGetCertInfoJson(secret, virtualIp)
        } catch (t: UnsatisfiedLinkError) {
            val escaped = (t.message ?: "UnsatisfiedLinkError")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
            """{"loaded":false,"virtualIp":"$virtualIp","error":"$escaped"}"""
        }
    }

    companion object {
        const val NATIVE_LIB_NAME: String = "tesmaps_wt"

        @Volatile
        var isNativeLoaded: Boolean = false
            private set

        @Volatile
        var nativeLoadError: String? = null
            private set

        @Volatile
        private var sliceEntryAvailable: Boolean = true

        @Volatile
        private var optionsEntryAvailable: Boolean = true

        init {
            try {
                System.loadLibrary(NATIVE_LIB_NAME)
                isNativeLoaded = true
                nativeLoadError = null
            } catch (e: UnsatisfiedLinkError) {
                isNativeLoaded = false
                nativeLoadError = e.message ?: "UnsatisfiedLinkError"
            } catch (e: SecurityException) {
                isNativeLoaded = false
                nativeLoadError = e.message ?: "SecurityException"
            }
        }
    }
}
