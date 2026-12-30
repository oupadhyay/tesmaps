package com.tesmaps.aap

/** Where Android Auto's voice input comes from. */
interface AapMicrophone {
    /**
     * Starts recording 16 kHz mono 16-bit little-endian PCM. [onPcm] takes chunks of any size, on any one thread.
     * Returns false if recording is not possible; Android Auto then reports that the microphone does not work.
     */
    fun start(onPcm: (ByteArray) -> Unit): Boolean

    /** No [start] callback may follow. Also called when the session ends. [reason] is for the log. */
    fun stop(reason: String)
}

/** Cuts PCM into frames of 2048 samples (128 ms), the size that head units send. */
internal class MicrophoneFramer(private val onFrame: (ByteArray) -> Unit) {
    private var frame = ByteArray(FRAME_BYTES)
    private var filled = 0

    fun add(pcm: ByteArray) {
        var at = 0
        while (at < pcm.size) {
            val count = minOf(FRAME_BYTES - filled, pcm.size - at)
            pcm.copyInto(frame, filled, at, at + count)
            filled += count
            at += count
            if (filled == FRAME_BYTES) {
                onFrame(frame)
                frame = ByteArray(FRAME_BYTES)
                filled = 0
            }
        }
    }

    companion object {
        const val FRAME_BYTES = 4096
        const val BYTES_PER_SECOND = 32_000
        const val FRAME_US = 128_000L
    }
}
