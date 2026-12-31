package com.tesmaps.app.ui

import com.tesmaps.app.CarLink
import com.tesmaps.app.Flag
import com.tesmaps.app.SmokeTestUiState
import com.tesmaps.app.StageHealth
import com.tesmaps.app.Tuning
import com.tesmaps.app.VideoPreset
import com.tesmaps.app.VideoSourceKind
import com.tesmaps.app.VpnFailureDiagnostic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SignStateTest {
    private val running = SmokeTestUiState(
        isServerRunning = true,
        vpnStage = StageHealth.OK,
        wtStage = StageHealth.OK,
        webStage = StageHealth.OK,
    )

    @Test
    fun coloursFollowTheRequestedStates() {
        assertEquals(SignColour.BLUE, signPhase(SmokeTestUiState()).colour)
        assertEquals(SignColour.BLUE, signPhase(running).colour)
        assertEquals(SignColour.BLACK, signPhase(running.copy(carLink = CarLink.CONNECTED)).colour)
        assertEquals(SignColour.ORANGE, signPhase(running.copy(carLink = CarLink.LOST)).colour)
        val blocked = SmokeTestUiState(
            vpnStage = StageHealth.ERROR,
            vpnBlock = VpnFailureDiagnostic.Cause.ACTIVE_OR_ALWAYS_ON_VPN,
        )
        assertEquals(SignPhase.VPN_BLOCKED, signPhase(blocked))
        assertEquals(SignColour.ORANGE, signPhase(blocked).colour)
    }

    @Test
    fun aShortReconnectDoesNotFlashOrange() {
        assertEquals(SignPhase.CONNECTED, signPhase(running.copy(carLink = CarLink.RECONNECTING)))
    }

    @Test
    fun aFailedUdpServerIsAProblemOnlyWithoutThePage() {
        val noUdp = running.copy(wtStage = StageHealth.ERROR)
        assertEquals(SignPhase.WAITING, signPhase(noUdp))
        assertEquals(SignPhase.PROBLEM, signPhase(noUdp.copy(webStage = StageHealth.OFF)))
        assertEquals(SignPhase.PROBLEM, signPhase(running.copy(webStage = StageHealth.ERROR)))
        assertEquals(SignPhase.PROBLEM, signPhase(SmokeTestUiState(vpnStage = StageHealth.ERROR)))
    }

    @Test
    fun aStillAndroidAutoPictureIsNotZeroFps() {
        val hd = VideoPreset.P1080_60
        assertEquals("1080p, still", pictureLabel(VideoSourceKind.ANDROID_AUTO, hd, StageHealth.OK, 0))
        assertEquals("1080p, 60 fps", pictureLabel(VideoSourceKind.ANDROID_AUTO, hd, StageHealth.OK, 60))
        assertEquals("1080p, 0 fps", pictureLabel(VideoSourceKind.TEST_PATTERN, hd, StageHealth.OK, 0))
        assertEquals("None", pictureLabel(VideoSourceKind.ANDROID_AUTO, hd, StageHealth.PENDING, 0))
        assertEquals("720p, 30 fps", pictureLabel(VideoSourceKind.ANDROID_AUTO, VideoPreset.P720_30, StageHealth.OK, 30))
    }

    @Test
    fun burnInShiftMovesEveryMinuteAndStaysSmall() {
        for (step in 0..100) {
            val (x, y) = burnInShift(step)
            assertTrue(abs(x) <= 4 && abs(y) <= 4)
            assertNotEquals(burnInShift(step), burnInShift(step + 1))
        }
    }

    @Test
    fun uiStateDefaultsToProvenFlagsAndVideoPresetsHaveDistinctLabels() {
        assertEquals(Tuning.DEFAULT_FLAGS, SmokeTestUiState().flags)
        val labels = VideoPreset.entries.map { it.label }
        assertEquals(listOf("1080p60", "720p60", "720p30"), labels)
        assertEquals(labels.size, labels.toSet().size)

        var toggled: Pair<Flag, Boolean>? = null
        val actions = SignActions(setFlag = { flag, on -> toggled = flag to on })
        actions.setFlag(Flag.QUICK_ACK, false)
        assertEquals(Flag.QUICK_ACK to false, toggled)
    }
}
