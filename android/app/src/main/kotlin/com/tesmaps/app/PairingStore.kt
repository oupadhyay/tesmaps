package com.tesmaps.app

import android.content.Context
import android.content.SharedPreferences
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset
import com.tesmaps.net.WireFormat
import java.security.SecureRandom

object PairingCodeGenerator {
    const val CODE_LENGTH: Int = 8
    // Unambiguous Crockford-like uppercase alphabet (excludes 0/O and 1/I for car typing)
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    private val NOT_CODE = Regex("[^A-Z0-9]")

    fun generate(): String {
        val chars = CharArray(CODE_LENGTH)
        for (i in 0 until CODE_LENGTH) {
            chars[i] = ALPHABET[random.nextInt(ALPHABET.length)]
        }
        return String(chars)
    }

    /**
     * Normalizes pairing secret exactly per the locked Phase 0 cert spec:
     * `secret.trim().uppercase().replace(/[^A-Z0-9]/g, "")`.
     */
    fun normalize(raw: String): String =
        raw.trim().uppercase().replace(NOT_CODE, "")

    fun formatForDisplay(code: String): String {
        val clean = normalize(code)
        return if (clean.length == 8) {
            "${clean.substring(0, 4)} ${clean.substring(4, 8)}"
        } else {
            clean
        }
    }
}

class PairingStore internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun getOrCreatePairingCode(): String {
        val existing = prefs.getString(KEY_PAIRING_CODE, null)
            ?.let { PairingCodeGenerator.normalize(it) }
            ?.takeIf { it.length == PairingCodeGenerator.CODE_LENGTH }
        if (existing != null) return existing
        return regeneratePairingCode()
    }

    fun regeneratePairingCode(): String {
        val fresh = PairingCodeGenerator.generate()
        prefs.edit().putString(KEY_PAIRING_CODE, fresh).apply()
        return fresh
    }

    fun getVirtualIpPreset(): VirtualIpPreset =
        VirtualIpPreset.fromIp(prefs.getString(KEY_VIRTUAL_IP, VirtualIpPreset.DEFAULT.ip))

    fun setVirtualIpPreset(preset: VirtualIpPreset) {
        prefs.edit().putString(KEY_VIRTUAL_IP, preset.ip).apply()
    }

    fun getVideoPreset(): VideoPreset =
        VideoPreset.fromId(prefs.getString(KEY_VIDEO_PRESET, VideoPreset.DEFAULT.id))

    fun setVideoPreset(preset: VideoPreset) {
        prefs.edit().putString(KEY_VIDEO_PRESET, preset.id).apply()
    }

    /** A choice in this app. The page sends its own saved choice when it connects, and must not undo a newer one. */
    fun chooseVideoPreset(preset: VideoPreset) {
        prefs.edit().putString(KEY_VIDEO_PRESET, preset.id).putBoolean(KEY_VIDEO_PRESET_CHOSEN, true).apply()
    }

    /** The choice of [chooseVideoPreset], once. Null if the page's choice is the newer one. */
    fun takeChosenVideoPreset(): VideoPreset? {
        if (!prefs.getBoolean(KEY_VIDEO_PRESET_CHOSEN, false)) return null
        prefs.edit().remove(KEY_VIDEO_PRESET_CHOSEN).apply()
        return getVideoPreset()
    }

    /** The car page's last shape (and optional DPR), so that the next session starts with it. Null for plain 16:9. */
    fun getViewport(): WireFormat.Viewport? =
        prefs.getString(KEY_VIEWPORT, null)?.let { raw ->
            val parts = raw.split('@', limit = 2)
            val dims = parts[0].split('x')
            WireFormat.Viewport.of(
                dims.getOrNull(0)?.toIntOrNull(),
                dims.getOrNull(1)?.toIntOrNull(),
                parts.getOrNull(1)?.toDoubleOrNull(),
            )
        }

    fun setViewport(viewport: WireFormat.Viewport?) {
        val serialized = viewport?.let {
            if (it.dpr != null) "${it.width}x${it.height}@${it.dpr}" else "${it.width}x${it.height}"
        }
        prefs.edit().putString(KEY_VIEWPORT, serialized).apply()
    }

    fun getTransportMode(): TransportMode = TransportMode.fromId(prefs.getString(KEY_TRANSPORT, null))

    fun setTransportMode(mode: TransportMode) {
        prefs.edit().putString(KEY_TRANSPORT, mode.id).apply()
    }

    fun getVideoSource(): VideoSourceKind = VideoSourceKind.fromId(prefs.getString(KEY_VIDEO_SOURCE, null))

    fun setVideoSource(source: VideoSourceKind) {
        prefs.edit().putString(KEY_VIDEO_SOURCE, source.id).apply()
    }

    fun getTuning(): Tuning = Tuning().with { prefs.getString(KEY_TUNING + it, null) }

    /** Stores only what differs from the default, so that a better default in a later version takes effect. */
    fun setTuning(tuning: Tuning) {
        val default = Tuning().settings()
        val edit = prefs.edit()
        for ((name, value) in tuning.settings()) {
            val diff = value.takeIf { it != default[name] }
            if (diff != null) edit.putString(KEY_TUNING + name, diff) else edit.remove(KEY_TUNING + name)
        }
        edit.apply()
    }

    fun getHfpPaddingMs(): Int =
        prefs.getInt(KEY_HFP_PADDING_MS, HfpScoAudioManager.DEFAULT_PADDING_MS)
            .coerceIn(HfpScoAudioManager.MIN_PADDING_MS, HfpScoAudioManager.MAX_PADDING_MS)

    fun setHfpPaddingMs(paddingMs: Int) {
        val clamped = paddingMs.coerceIn(
            HfpScoAudioManager.MIN_PADDING_MS,
            HfpScoAudioManager.MAX_PADDING_MS,
        )
        prefs.edit().putInt(KEY_HFP_PADDING_MS, clamped).apply()
    }

    companion object {
        private const val PREFS_NAME = "tesmaps_phase0_prefs"
        private const val KEY_PAIRING_CODE = "pairing_code"
        private const val KEY_VIRTUAL_IP = "virtual_ip"
        private const val KEY_VIEWPORT = "viewport"
        private const val KEY_VIDEO_PRESET = "video_preset"
        private const val KEY_VIDEO_PRESET_CHOSEN = "video_preset_chosen_here"
        private const val KEY_TRANSPORT = "transport"
        private const val KEY_VIDEO_SOURCE = "video_source"
        /** Prefixed to each [Tuning] setting key. Only non-default overrides are persisted. */
        private const val KEY_TUNING = "tuning_"
        private const val KEY_HFP_PADDING_MS = "hfp_padding_ms"
    }
}
