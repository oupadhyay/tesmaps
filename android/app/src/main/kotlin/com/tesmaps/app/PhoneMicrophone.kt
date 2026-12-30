package com.tesmaps.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.tesmaps.aap.AapMicrophone
import com.tesmaps.audio.AudioMetrics
import java.util.Locale

/**
 * The phone's own microphone for Android Auto voice input. The car's microphone would need a Bluetooth call link,
 * which interrupts the car's music.
 *
 * Android gives silence, not an error, to an app that may not record in the background. So [onEvent] reports the
 * level and whether Android silenced the recording.
 */
class PhoneMicrophone(
    private val context: Context,
    private val onEvent: (event: String, detail: String?) -> Unit,
) : AapMicrophone {
    private class Recording(val recorder: AudioRecord) {
        @Volatile var stopped = false
        @Volatile var stopReason: String? = null
        lateinit var thread: Thread
    }

    private var current: Recording? = null

    @SuppressLint("MissingPermission") // Checked first.
    @Synchronized
    override fun start(onPcm: (ByteArray) -> Unit): Boolean {
        stop("Android Auto opened it again")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onEvent("voice_error", "Voice input needs the microphone permission")
            return false
        }
        var recorder: AudioRecord? = null
        try {
            val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, SAMPLE_RATE)) // At least 0.5 s.
                .build()
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "recorder did not initialize" }
            context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?.let { recorder.preferredDevice = it }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "recording did not start" }
        } catch (t: Exception) {
            recorder?.release()
            onEvent("voice_error", "Voice input failed: ${t.message}")
            return false
        }
        val recording = Recording(recorder)
        recording.thread = Thread({ read(recording, onPcm) }, "tesmaps-mic").apply { isDaemon = true }
        current = recording
        onEvent("voice_start", null)
        recording.thread.start()
        return true
    }

    @Synchronized
    override fun stop(reason: String) {
        val recording = current ?: return
        current = null
        recording.stopReason = reason
        recording.stopped = true
        runCatching { recording.recorder.stop() } // Ends a blocked read.
        recording.thread.join(1_000)
    }

    private fun read(recording: Recording, onPcm: (ByteArray) -> Unit) {
        val recorder = recording.recorder
        val samples = ShortArray(SAMPLE_RATE / 50)
        var total = 0L
        var peakDbfs = AudioMetrics.MIN_DBFS
        var silenced = false
        try {
            while (!recording.stopped) {
                val count = recorder.read(samples, 0, samples.size)
                if (count <= 0) break
                if (recording.stopped) break
                total += count
                peakDbfs = maxOf(peakDbfs, AudioMetrics.computeLevel(samples, count).peakDbfs)
                if (total % SAMPLE_RATE < count) { // once a second
                    silenced = silenced || recorder.activeRecordingConfiguration?.isClientSilenced == true
                }
                val pcm = ByteArray(count * 2)
                for (i in 0 until count) {
                    pcm[2 * i] = samples[i].toByte()
                    pcm[2 * i + 1] = (samples[i].toInt() shr 8).toByte()
                }
                onPcm(pcm)
            }
        } finally {
            recorder.release()
            onEvent(
                "voice_stop",
                String.format(
                    Locale.US, "%.1f s, peak %.0f dBFS%s, %s",
                    total.toDouble() / SAMPLE_RATE, peakDbfs, if (silenced) ", silenced by Android" else "",
                    recording.stopReason ?: "the recorder failed",
                ),
            )
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
    }
}
