package com.tesmaps.app.ui

import com.tesmaps.app.CarLink
import com.tesmaps.app.SmokeTestUiState
import com.tesmaps.app.StageHealth
import com.tesmaps.app.VideoPreset
import com.tesmaps.app.VideoSourceKind

/** Blue: ready or waiting. Orange: needs attention. Black: connected, or not touched for [DIM_AFTER_MS]. */
enum class SignColour { BLUE, ORANGE, BLACK }

enum class SignPhase(val colour: SignColour) {
    READY(SignColour.BLUE),
    WAITING(SignColour.BLUE),
    CONNECTED(SignColour.BLACK),
    LOST(SignColour.ORANGE),
    VPN_BLOCKED(SignColour.ORANGE),
    PROBLEM(SignColour.ORANGE),
}

const val DIM_AFTER_MS = 30_000L
const val BURN_IN_STEP_MS = 60_000L

fun signPhase(state: SmokeTestUiState): SignPhase = when {
    !state.isServerRunning -> when {
        state.vpnBlock != null -> SignPhase.VPN_BLOCKED
        state.vpnStage == StageHealth.ERROR -> SignPhase.PROBLEM
        else -> SignPhase.READY
    }
    state.carLink == CarLink.CONNECTED || state.carLink == CarLink.RECONNECTING -> SignPhase.CONNECTED
    // The car needs the page. It can do without UDP, because the page then uses TCP.
    state.vpnStage == StageHealth.ERROR || state.webStage == StageHealth.ERROR ||
        (state.wtStage == StageHealth.ERROR && state.webStage != StageHealth.OK) -> SignPhase.PROBLEM
    state.carLink == CarLink.LOST -> SignPhase.LOST
    else -> SignPhase.WAITING
}

/** Android Auto sends no frames while its picture does not change, so zero frames is not a fault there. */
fun pictureLabel(source: VideoSourceKind, preset: VideoPreset, stage: StageHealth, fps: Int): String {
    val rate = when {
        stage != StageHealth.OK -> return "None"
        fps == 0 && source == VideoSourceKind.ANDROID_AUTO -> "still"
        else -> "$fps fps"
    }
    return "${preset.height}p, $rate"
}

/** Offset in dp for the given step. A slow loop, so that no pixel stays lit for hours. */
fun burnInShift(step: Int): Pair<Int, Int> = BURN_IN_PATH[step.mod(BURN_IN_PATH.size)]

private val BURN_IN_PATH = listOf(0 to 0, 4 to 0, 4 to 4, 0 to 4, -4 to 4, -4 to 0, -4 to -4, 0 to -4, 4 to -4)
