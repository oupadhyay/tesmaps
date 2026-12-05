package com.tesmaps.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Probes microphone input on two paths for Phase 0 hardware validation:
 * - [MicMode.BT_HFP_SCO]: `AudioSource.VOICE_COMMUNICATION` @ 16 kHz mono (Tesla cabin mic via SCO)
 * - [MicMode.PIXEL_BUILTIN]: `AudioSource.VOICE_RECOGNITION` @ 16 kHz mono (Pixel built-in mic)
 *
 * Wraps `AudioRecord` creation/start in `try/catch (SecurityException)` to safely capture
 * Android 15/16 `microphone` Foreground Service eligibility and runtime permission outcomes.
 */
class MicProbeManager(
    context: Context,
) {
    enum class MicMode(val wireName: String, val displayName: String, val audioSource: Int) {
        BT_HFP_SCO("mic_sco", "BT HFP SCO Mic", MediaRecorder.AudioSource.VOICE_COMMUNICATION),
        PIXEL_BUILTIN("mic_phone", "Pixel Built-in Mic", MediaRecorder.AudioSource.VOICE_RECOGNITION),
    }

    data class MicProbeState(
        val isProbing: Boolean = false,
        val activeMode: MicMode? = null,
        val rmsDbfs: Double = AudioMetrics.MIN_DBFS,
        val peakDbfs: Double = AudioMetrics.MIN_DBFS,
        val startupLatencyMs: Long = -1L,
        val routedDeviceName: String? = null,
        val lastError: String? = null,
    )

    data class MicProbeResult(
        val mode: MicMode,
        val success: Boolean,
        val startupLatencyMs: Long,
        val avgRmsDbfs: Double,
        val maxPeakDbfs: Double,
        val buffersRead: Int,
        val routedDeviceName: String?,
        val securityExceptionCaptured: Boolean = false,
        val error: String? = null,
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stopRequested = AtomicBoolean(false)

    private val _state = MutableStateFlow(MicProbeState())
    val state: StateFlow<MicProbeState> = _state.asStateFlow()

    fun stopProbe() {
        stopRequested.set(true)
    }

    @SuppressLint("MissingPermission")
    suspend fun runProbe(
        mode: MicMode,
        durationMs: Long = DEFAULT_PROBE_DURATION_MS,
        onLiveLevel: ((rmsDbfs: Double, peakDbfs: Double) -> Unit)? = null,
    ): MicProbeResult = withContext(Dispatchers.IO) {
        stopRequested.set(false)
        val startElapsed = SystemClock.elapsedRealtime()
        var scoAcquired = false
        var recorder: AudioRecord? = null

        _state.value = MicProbeState(
            isProbing = true,
            activeMode = mode,
            rmsDbfs = AudioMetrics.MIN_DBFS,
            peakDbfs = AudioMetrics.MIN_DBFS,
            startupLatencyMs = -1L,
            routedDeviceName = null,
            lastError = null,
        )

        try {
            if (mode == MicMode.BT_HFP_SCO) {
                scoAcquired = tryRouteScoForMic()
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(1280)

            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_HZ)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            recorder = AudioRecord.Builder()
                .setAudioSource(mode.audioSource)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                val msg = "AudioRecord failed to initialize for ${mode.displayName} (state=${recorder.state})"
                _state.value = _state.value.copy(isProbing = false, activeMode = null, lastError = msg)
                return@withContext MicProbeResult(
                    mode = mode,
                    success = false,
                    startupLatencyMs = -1L,
                    avgRmsDbfs = AudioMetrics.MIN_DBFS,
                    maxPeakDbfs = AudioMetrics.MIN_DBFS,
                    buffersRead = 0,
                    routedDeviceName = null,
                    error = msg,
                )
            }

            if (mode == MicMode.PIXEL_BUILTIN) {
                val builtinMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                if (builtinMic != null) {
                    recorder.preferredDevice = builtinMic
                }
            }

            recorder.startRecording()

            val buffer = ShortArray(320) // 20 ms @ 16 kHz
            var firstBufferLatencyMs = -1L
            var buffersRead = 0
            var rmsSumDb = 0.0
            var maxPeakDb = AudioMetrics.MIN_DBFS
            var routedName: String? = null
            val deadline = SystemClock.elapsedRealtime() + durationMs

            while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    if (firstBufferLatencyMs < 0L) {
                        firstBufferLatencyMs = SystemClock.elapsedRealtime() - startElapsed
                        routedName = describeDevice(recorder.routedDevice)
                    }
                    val level = AudioMetrics.computeLevel(buffer, read)
                    buffersRead++
                    rmsSumDb += level.rmsDbfs
                    if (level.peakDbfs > maxPeakDb) maxPeakDb = level.peakDbfs
                    _state.value = MicProbeState(
                        isProbing = true,
                        activeMode = mode,
                        rmsDbfs = level.rmsDbfs,
                        peakDbfs = level.peakDbfs,
                        startupLatencyMs = firstBufferLatencyMs,
                        routedDeviceName = routedName,
                        lastError = null,
                    )
                    onLiveLevel?.invoke(level.rmsDbfs, level.peakDbfs)
                } else if (read < 0) {
                    val msg = "AudioRecord.read returned error code $read"
                    Log.w(TAG, msg)
                    break
                }
            }

            val avgRms = if (buffersRead > 0) rmsSumDb / buffersRead else AudioMetrics.MIN_DBFS
            _state.value = _state.value.copy(
                isProbing = false,
                activeMode = null,
                rmsDbfs = avgRms,
                peakDbfs = maxPeakDb,
                startupLatencyMs = firstBufferLatencyMs,
                routedDeviceName = routedName,
                lastError = null,
            )

            MicProbeResult(
                mode = mode,
                success = buffersRead > 0,
                startupLatencyMs = firstBufferLatencyMs,
                avgRmsDbfs = avgRms,
                maxPeakDbfs = maxPeakDb,
                buffersRead = buffersRead,
                routedDeviceName = routedName,
                error = if (buffersRead == 0) "No audio buffers received" else null,
            )
        } catch (se: SecurityException) {
            val msg = "SecurityException (${mode.displayName}): ${se.message}"
            Log.e(TAG, msg, se)
            _state.value = _state.value.copy(
                isProbing = false,
                activeMode = null,
                lastError = msg,
            )
            MicProbeResult(
                mode = mode,
                success = false,
                startupLatencyMs = -1L,
                avgRmsDbfs = AudioMetrics.MIN_DBFS,
                maxPeakDbfs = AudioMetrics.MIN_DBFS,
                buffersRead = 0,
                routedDeviceName = null,
                securityExceptionCaptured = true,
                error = msg,
            )
        } catch (t: Throwable) {
            val msg = "Mic probe failed (${t.javaClass.simpleName}): ${t.message}"
            Log.e(TAG, msg, t)
            _state.value = _state.value.copy(
                isProbing = false,
                activeMode = null,
                lastError = msg,
            )
            MicProbeResult(
                mode = mode,
                success = false,
                startupLatencyMs = -1L,
                avgRmsDbfs = AudioMetrics.MIN_DBFS,
                maxPeakDbfs = AudioMetrics.MIN_DBFS,
                buffersRead = 0,
                routedDeviceName = null,
                error = msg,
            )
        } finally {
            if (recorder != null) {
                try {
                    recorder.stop()
                } catch (_: IllegalStateException) {
                }
                recorder.release()
            }
            if (scoAcquired) {
                releaseScoForMic()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun tryRouteScoForMic(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDevice = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (scoDevice != null) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.setCommunicationDevice(scoDevice)
                } else {
                    false
                }
            } else {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                true
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "SCO routing skipped due to SecurityException: ${se.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseScoForMic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
    }

    private fun describeDevice(device: AudioDeviceInfo?): String? {
        if (device == null) return null
        val typeName = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
            else -> "TYPE_${device.type}"
        }
        val product = device.productName?.toString()?.takeIf { it.isNotBlank() }
        return if (product != null) "$typeName ($product)" else typeName
    }

    companion object {
        private const val TAG = "MicProbeManager"
        const val SAMPLE_RATE_HZ: Int = 16_000
        const val DEFAULT_PROBE_DURATION_MS: Long = 4_000L
    }
}
