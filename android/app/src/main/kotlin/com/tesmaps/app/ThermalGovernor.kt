package com.tesmaps.app

/**
 * Hysteresis-protected thermal governor that automatically steps down video resolution/frame rate
 * on sustained moderate/severe heat so the phone cools before hardware encoder throttling kicks in,
 * and smoothly steps back up once sustained cool if the user has not manually pinned a lower preset.
 *
 * Pure Kotlin with injectable monotonic clock for deterministic JVM unit testing.
 */
class ThermalGovernor(
    initialPreset: VideoPreset = VideoPreset.DEFAULT,
    private val clockMs: () -> Long,
    private val stepDownSustainMs: Long = STEP_DOWN_SUSTAIN_MS,
    private val stepDownCooldownMs: Long = STEP_DOWN_COOLDOWN_MS,
    private val stepUpSustainMs: Long = STEP_UP_SUSTAIN_MS,
    private val manualOverrideGraceMs: Long = MANUAL_OVERRIDE_GRACE_MS,
) {
    enum class ActionKind { STEP_DOWN, STEP_UP }

    data class Decision(
        val kind: ActionKind,
        val from: VideoPreset,
        val to: VideoPreset,
        val thermalStatus: Int,
        val reason: String,
    )

    var currentPreset: VideoPreset = initialPreset
        private set

    /** The ceiling preset desired by the user; auto step-up never exceeds this. */
    var targetPreset: VideoPreset = initialPreset
        private set

    val isSteppedDown: Boolean get() = currentPreset != targetPreset

    private var hotSinceMs: Long? = null
    private var coolSinceMs: Long? = null
    private var lastStepDownMs: Long = NEVER_MS
    private var manualOverrideUntilMs: Long = NEVER_MS

    /** Resets governor state for a new streaming session starting at [preset]. */
    @Synchronized
    fun reset(preset: VideoPreset) {
        currentPreset = preset
        targetPreset = preset
        hotSinceMs = null
        coolSinceMs = null
        lastStepDownMs = NEVER_MS
        manualOverrideUntilMs = NEVER_MS
    }

    /**
     * Records an explicit user preset selection (from phone UI or car page).
     * Updates [targetPreset] so auto step-up never overrides a user-chosen lower preset,
     * and pauses auto step-down for [manualOverrideGraceMs] when the user explicitly changes preset.
     */
    @Synchronized
    fun onUserPresetSelected(preset: VideoPreset, explicitOverride: Boolean = true) {
        val changed = preset != currentPreset
        currentPreset = preset
        targetPreset = preset
        hotSinceMs = null
        coolSinceMs = null
        if (explicitOverride && changed) {
            manualOverrideUntilMs = clockMs() + manualOverrideGraceMs
        }
    }

    /**
     * Reconciles a non-explicit `client_config` sent automatically by the browser on connect,
     * Wi-Fi reconnect, or viewport resize with its saved [pagePreset].
     *
     * Never bumps an actively thermally stepped-down stream back up and never starts a manual
     * override lockout; returns the effective preset that should be streamed right now.
     */
    @Synchronized
    fun onClientConfig(pagePreset: VideoPreset): VideoPreset {
        val wasSteppedDown = isSteppedDown
        targetPreset = pagePreset
        if (wasSteppedDown) {
            if (pagePreset.pixelRatePerSec < currentPreset.pixelRatePerSec) {
                currentPreset = pagePreset
                coolSinceMs = null
            }
            return currentPreset
        }
        currentPreset = pagePreset
        coolSinceMs = null
        return currentPreset
    }

    /**
     * Evaluates [thermalStatus] (`PowerManager.THERMAL_STATUS_*`, 0=NONE..6=SHUTDOWN) at the current clock
     * time and returns a [Decision] if the preset should change.
     */
    @Synchronized
    fun evaluate(thermalStatus: Int): Decision? {
        val now = clockMs()

        if (thermalStatus >= STEP_DOWN_THERMAL_STATUS) {
            coolSinceMs = null
            if (hotSinceMs == null) hotSinceMs = now

            val nextDown = currentPreset.stepDown()
            if (nextDown != null &&
                now >= manualOverrideUntilMs &&
                now - hotSinceMs!! >= stepDownSustainMs &&
                now - lastStepDownMs >= stepDownCooldownMs
            ) {
                val from = currentPreset
                currentPreset = nextDown
                lastStepDownMs = now
                // Keep hotSinceMs anchored at now so any further step-down still requires sustained heat + cooldown.
                hotSinceMs = now
                return Decision(
                    kind = ActionKind.STEP_DOWN,
                    from = from,
                    to = nextDown,
                    thermalStatus = thermalStatus,
                    reason = "sustained thermal=$thermalStatus for ${stepDownSustainMs / 1000}s",
                )
            }
            return null
        }

        // Below MODERATE: clear sustained-heat timer so brief thermal spikes never cause flapping.
        hotSinceMs = null

        if (thermalStatus == THERMAL_STATUS_NONE && currentPreset != targetPreset) {
            if (coolSinceMs == null) coolSinceMs = now
            val nextUp = currentPreset.stepUp()
            if (nextUp != null &&
                nextUp.pixelRatePerSec <= targetPreset.pixelRatePerSec &&
                now - coolSinceMs!! >= stepUpSustainMs
            ) {
                val from = currentPreset
                currentPreset = nextUp
                coolSinceMs = if (currentPreset != targetPreset) now else null
                return Decision(
                    kind = ActionKind.STEP_UP,
                    from = from,
                    to = nextUp,
                    thermalStatus = thermalStatus,
                    reason = "sustained cool (thermal=0) for ${stepUpSustainMs / 1000}s",
                )
            }
            return null
        }

        // THERMAL_STATUS_LIGHT (1) or already at targetPreset: reset cool timer (strong hysteresis).
        coolSinceMs = null
        return null
    }

    companion object {
        const val THERMAL_STATUS_NONE = 0
        const val THERMAL_STATUS_LIGHT = 1
        const val THERMAL_STATUS_MODERATE = 2
        const val THERMAL_STATUS_SEVERE = 3

        /** Trigger proactive step-down on sustained MODERATE (2) before Pixel hits SEVERE (3). */
        const val STEP_DOWN_THERMAL_STATUS = THERMAL_STATUS_MODERATE
        const val STEP_DOWN_SUSTAIN_MS = 45_000L
        const val STEP_DOWN_COOLDOWN_MS = 120_000L
        const val STEP_UP_SUSTAIN_MS = 180_000L
        const val MANUAL_OVERRIDE_GRACE_MS = 180_000L

        // Start rate-limit timestamps far in the past (never 0L, which breaks near boot or zero test clocks).
        private const val NEVER_MS = Long.MIN_VALUE / 4
    }
}
