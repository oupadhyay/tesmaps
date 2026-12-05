package com.tesmaps.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

/**
 * Manages Bluetooth HFP SCO voice-guidance playback to the Tesla head unit:
 * - Android 12+ (API 31+): [AudioManager.setCommunicationDevice] (`TYPE_BLUETOOTH_SCO`) +
 *   [AudioManager.OnCommunicationDeviceChangedListener] to measure exact SCO setup latency.
 * - Android 11 (API 30): `startBluetoothSco()` + `ACTION_SCO_AUDIO_STATE_UPDATED` fallback.
 * - Configurable leading silence padding (default 400 ms) so opening syllables are never clipped.
 * - Plays 16 kHz mono speech via [AudioTrack] (`USAGE_VOICE_COMMUNICATION`, `CONTENT_TYPE_SPEECH`).
 * - Always releases via `clearCommunicationDevice()` + `MODE_NORMAL` + a **2-second idle watchdog**
 *   so the Tesla never gets stuck in a phantom HFP call state.
 */
class HfpScoAudioManager(
    context: Context,
) {
    data class HfpScoState(
        val isActive: Boolean = false,
        val isRoutingSco: Boolean = false,
        val scoDeviceName: String? = null,
        val lastScoSetupMs: Long = -1L,
        val leadingSilenceMs: Int = DEFAULT_PADDING_MS,
        val lastStatus: String = "Idle",
        val lastError: String? = null,
    )

    data class PlaybackResult(
        val success: Boolean,
        val scoConnected: Boolean,
        val scoSetupMs: Long,
        val deviceName: String?,
        val leadingSilenceMs: Int,
        val durationMs: Long,
        val error: String? = null,
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tesmaps-sco-cb").apply { isDaemon = true }
    }
    private val playMutex = Mutex()

    private val _state = MutableStateFlow(HfpScoState())
    val state: StateFlow<HfpScoState> = _state.asStateFlow()

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var idleWatchdogJob: Job? = null

    @Volatile
    private var api31Listener: AudioManager.OnCommunicationDeviceChangedListener? = null

    @Volatile
    private var legacyScoReceiver: BroadcastReceiver? = null

    @Volatile
    private var scoRouteActive: Boolean = false

    fun setLeadingSilenceMs(paddingMs: Int) {
        val clamped = paddingMs.coerceIn(MIN_PADDING_MS, MAX_PADDING_MS)
        _state.value = _state.value.copy(leadingSilenceMs = clamped)
    }

    /**
     * Plays a 16 kHz mono PCM clip over BT HFP SCO (with leading silence padding) and
     * automatically tears down SCO afterwards, backed by a 2-second idle watchdog.
     */
    suspend fun playTestClip(
        paddingMs: Int = _state.value.leadingSilenceMs,
        durationMs: Int = SyntheticAudioGenerator.DEFAULT_DURATION_MS,
    ): PlaybackResult {
        val clip = SyntheticAudioGenerator.generateHfpClip16kMono(durationMs)
        return playPcm16kMono(clip, paddingMs)
    }

    suspend fun playPcm16kMono(
        pcm16kMono: ShortArray,
        paddingMs: Int = _state.value.leadingSilenceMs,
    ): PlaybackResult = playMutex.withLock {
        val clampedPadding = paddingMs.coerceIn(MIN_PADDING_MS, MAX_PADDING_MS)
        val padded = SyntheticAudioGenerator.prependSilence16kMono(pcm16kMono, clampedPadding)
        val expectedDurationMs = (padded.size * 1000L) / SyntheticAudioGenerator.SAMPLE_RATE_HFP

        _state.value = _state.value.copy(
            isActive = true,
            isRoutingSco = true,
            leadingSilenceMs = clampedPadding,
            lastStatus = "Acquiring BT HFP SCO...",
            lastError = null,
        )

        var scoConnected = false
        var scoSetupMs = -1L
        var deviceName: String? = null
        val playStartElapsed = SystemClock.elapsedRealtime()

        try {
            armIdleWatchdog(SCO_SETUP_TIMEOUT_MS + expectedDurationMs + IDLE_WATCHDOG_MS)

            val route = acquireScoRoute()
            scoConnected = route.connected
            scoSetupMs = route.setupMs
            deviceName = route.deviceName

            if (!route.connected) {
                val err = route.error ?: "No Bluetooth HFP SCO device available"
                Log.w(TAG, "HFP SCO acquire failed: $err")
                _state.value = _state.value.copy(
                    isActive = false,
                    isRoutingSco = false,
                    scoDeviceName = deviceName,
                    lastScoSetupMs = scoSetupMs,
                    lastStatus = "SCO unavailable",
                    lastError = err,
                )
                releaseScoNowInternal()
                return@withLock PlaybackResult(
                    success = false,
                    scoConnected = false,
                    scoSetupMs = scoSetupMs,
                    deviceName = deviceName,
                    leadingSilenceMs = clampedPadding,
                    durationMs = 0L,
                    error = err,
                )
            }

            _state.value = _state.value.copy(
                isRoutingSco = false,
                scoDeviceName = deviceName,
                lastScoSetupMs = scoSetupMs,
                lastStatus = "Playing HFP (${scoSetupMs} ms SCO + ${clampedPadding} ms pad)",
            )

            armIdleWatchdog(expectedDurationMs + IDLE_WATCHDOG_MS)
            streamAudioTrack(padded)
            // Short tail drain so last marker tone flushes cleanly over SCO air link
            delay(150L)

            val actualDuration = SystemClock.elapsedRealtime() - playStartElapsed
            // Schedule 2-second idle watchdog AND tear down cleanly right after one-shot test playback
            armIdleWatchdog(IDLE_WATCHDOG_MS)
            releaseScoNowInternal()

            _state.value = _state.value.copy(
                isActive = false,
                isRoutingSco = false,
                scoDeviceName = deviceName,
                lastScoSetupMs = scoSetupMs,
                lastStatus = "Completed (SCO ${scoSetupMs} ms)",
                lastError = null,
            )

            PlaybackResult(
                success = true,
                scoConnected = true,
                scoSetupMs = scoSetupMs,
                deviceName = deviceName,
                leadingSilenceMs = clampedPadding,
                durationMs = actualDuration,
            )
        } catch (se: SecurityException) {
            val msg = "SecurityException during HFP SCO: ${se.message}"
            Log.e(TAG, msg, se)
            releaseScoNowInternal()
            _state.value = _state.value.copy(
                isActive = false,
                isRoutingSco = false,
                lastStatus = "Permission error",
                lastError = msg,
            )
            PlaybackResult(
                success = false,
                scoConnected = scoConnected,
                scoSetupMs = scoSetupMs,
                deviceName = deviceName,
                leadingSilenceMs = clampedPadding,
                durationMs = 0L,
                error = msg,
            )
        } catch (t: Throwable) {
            val msg = "HFP SCO error (${t.javaClass.simpleName}): ${t.message}"
            Log.e(TAG, msg, t)
            releaseScoNowInternal()
            _state.value = _state.value.copy(
                isActive = false,
                isRoutingSco = false,
                lastStatus = "Error",
                lastError = msg,
            )
            PlaybackResult(
                success = false,
                scoConnected = scoConnected,
                scoSetupMs = scoSetupMs,
                deviceName = deviceName,
                leadingSilenceMs = clampedPadding,
                durationMs = 0L,
                error = msg,
            )
        }
    }

    /**
     * Resets the 2-second idle watchdog timer. When it expires with no active playback,
     * SCO is unconditionally released so the Tesla never sticks in a phantom call.
     */
    fun resetIdleWatchdog(timeoutMs: Long = IDLE_WATCHDOG_MS) {
        armIdleWatchdog(timeoutMs)
    }

    private fun armIdleWatchdog(timeoutMs: Long) {
        idleWatchdogJob?.cancel()
        idleWatchdogJob = scope.launch {
            delay(timeoutMs)
            if (scoRouteActive) {
                Log.w(TAG, "2-second HFP SCO idle watchdog fired; clearing communication device")
                releaseScoNowInternal()
                _state.value = _state.value.copy(
                    isActive = false,
                    isRoutingSco = false,
                    lastStatus = "Released by idle watchdog",
                )
            }
        }
    }

    fun stopAndRelease() {
        val track = activeTrack
        if (track != null) {
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: IllegalStateException) {
            }
        }
        releaseScoNowInternal()
        _state.value = _state.value.copy(
            isActive = false,
            isRoutingSco = false,
            lastStatus = "Idle",
        )
    }

    fun release() {
        stopAndRelease()
        idleWatchdogJob?.cancel()
        callbackExecutor.shutdownNow()
    }

    private data class ScoRouteOutcome(
        val connected: Boolean,
        val setupMs: Long,
        val deviceName: String?,
        val error: String? = null,
    )

    private suspend fun acquireScoRoute(): ScoRouteOutcome {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            acquireScoApi31()
        } else {
            acquireScoLegacyApi30()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun acquireScoApi31(): ScoRouteOutcome {
        val devices = audioManager.availableCommunicationDevices
        val scoDevice = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: return ScoRouteOutcome(
                connected = false,
                setupMs = -1L,
                deviceName = null,
                error = "No TYPE_BLUETOOTH_SCO device in availableCommunicationDevices (count=${devices.size})",
            )

        val devName = scoDevice.productName?.toString() ?: "Bluetooth SCO"
        val startMs = SystemClock.elapsedRealtime()
        val deferred = CompletableDeferred<Long>()

        val listener = AudioManager.OnCommunicationDeviceChangedListener { activeDevice ->
            if (activeDevice != null && activeDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                deferred.complete(SystemClock.elapsedRealtime() - startMs)
            }
        }
        api31Listener = listener
        audioManager.addOnCommunicationDeviceChangedListener(callbackExecutor, listener)

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        scoRouteActive = true

        // Fast-path if already routed to this SCO device
        val alreadyActive = audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        val requested = audioManager.setCommunicationDevice(scoDevice)
        if (!requested) {
            return ScoRouteOutcome(
                connected = false,
                setupMs = -1L,
                deviceName = devName,
                error = "AudioManager.setCommunicationDevice($devName) returned false",
            )
        }
        if (alreadyActive) {
            deferred.complete(SystemClock.elapsedRealtime() - startMs)
        }

        val elapsed = withTimeoutOrNull(SCO_SETUP_TIMEOUT_MS) { deferred.await() }
        return if (elapsed != null) {
            ScoRouteOutcome(connected = true, setupMs = elapsed, deviceName = devName)
        } else {
            // Check once more if active in case listener callback raced
            val activeNow = audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            val fallbackMs = SystemClock.elapsedRealtime() - startMs
            if (activeNow) {
                ScoRouteOutcome(connected = true, setupMs = fallbackMs, deviceName = devName)
            } else {
                ScoRouteOutcome(
                    connected = false,
                    setupMs = -1L,
                    deviceName = devName,
                    error = "Timed out (${SCO_SETUP_TIMEOUT_MS} ms) waiting for SCO device $devName",
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun acquireScoLegacyApi30(): ScoRouteOutcome {
        if (!audioManager.isBluetoothScoAvailableOffCall) {
            return ScoRouteOutcome(
                connected = false,
                setupMs = -1L,
                deviceName = null,
                error = "Bluetooth SCO off-call is not available on this device",
            )
        }
        val startMs = SystemClock.elapsedRealtime()
        val deferred = CompletableDeferred<Long>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED,
                )
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    deferred.complete(SystemClock.elapsedRealtime() - startMs)
                }
            }
        }
        legacyScoReceiver = receiver
        appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.startBluetoothSco()
        audioManager.isBluetoothScoOn = true
        scoRouteActive = true

        val elapsed = withTimeoutOrNull(SCO_SETUP_TIMEOUT_MS) { deferred.await() }
        return if (elapsed != null) {
            ScoRouteOutcome(connected = true, setupMs = elapsed, deviceName = "Bluetooth SCO (API 30)")
        } else {
            ScoRouteOutcome(
                connected = false,
                setupMs = -1L,
                deviceName = "Bluetooth SCO (API 30)",
                error = "Timed out (${SCO_SETUP_TIMEOUT_MS} ms) waiting for ACTION_SCO_AUDIO_STATE_UPDATED",
            )
        }
    }

    private suspend fun streamAudioTrack(samples: ShortArray) = withContext(Dispatchers.IO) {
        val sampleRate = SyntheticAudioGenerator.SAMPLE_RATE_HFP
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        activeTrack = track
        try {
            track.play()
            var offset = 0
            val chunkSamples = 320 // 20 ms @ 16 kHz
            while (offset < samples.size && isActive) {
                val count = minOf(chunkSamples, samples.size - offset)
                val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    Log.w(TAG, "AudioTrack.write returned error code $written")
                    break
                }
                offset += written
                armIdleWatchdog(IDLE_WATCHDOG_MS)
            }
        } finally {
            activeTrack = null
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseScoNowInternal() {
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = api31Listener
            api31Listener = null
            if (listener != null) {
                try {
                    audioManager.removeOnCommunicationDeviceChangedListener(listener)
                } catch (_: Throwable) {
                }
            }
            try {
                audioManager.clearCommunicationDevice()
            } catch (t: Throwable) {
                Log.w(TAG, "clearCommunicationDevice error", t)
            }
        } else {
            val receiver = legacyScoReceiver
            legacyScoReceiver = null
            if (receiver != null) {
                try {
                    appContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                }
            }
            try {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            } catch (_: Throwable) {
            }
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
        scoRouteActive = false
    }

    companion object {
        private const val TAG = "HfpScoAudioManager"
        const val DEFAULT_PADDING_MS: Int = 400
        const val MIN_PADDING_MS: Int = 0
        const val MAX_PADDING_MS: Int = 800
        const val IDLE_WATCHDOG_MS: Long = 2_000L
        private const val SCO_SETUP_TIMEOUT_MS: Long = 3_000L
    }
}
