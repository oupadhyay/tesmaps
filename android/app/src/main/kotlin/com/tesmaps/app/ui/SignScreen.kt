package com.tesmaps.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tesmaps.app.CarWait
import com.tesmaps.app.Flag
import com.tesmaps.app.PairingCodeGenerator
import com.tesmaps.app.SmokeTestUiState
import com.tesmaps.app.StageHealth
import com.tesmaps.app.VideoPreset
import com.tesmaps.app.VideoSourceKind
import com.tesmaps.app.VpnFailureDiagnostic
import com.tesmaps.app.ui.theme.SignPalette
import com.tesmaps.app.ui.theme.SignType
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset
import kotlinx.coroutines.delay

/** What the screen can ask for. */
class SignActions(
    val toggleServer: () -> Unit = {},
    val copyPairingCode: () -> Unit = {},
    val newPairingCode: () -> Unit = {},
    val selectAddress: (VirtualIpPreset) -> Unit = {},
    val selectResolution: (VideoPreset) -> Unit = {},
    val selectTransport: (TransportMode) -> Unit = {},
    val selectSource: (VideoSourceKind) -> Unit = {},
    val setFlag: (Flag, Boolean) -> Unit = { _, _ -> },
    val changeVoicePause: (Int) -> Unit = {},
    val testWebAudio: () -> Unit = {},
    val testBluetoothAudio: () -> Unit = {},
    val testCarMicrophone: () -> Unit = {},
    val testPhoneMicrophone: () -> Unit = {},
    val refreshPicture: () -> Unit = {},
    val exportReport: () -> Unit = {},
    val openVpnSettings: () -> Unit = {},
    val startWithoutVpn: () -> Unit = {},
)

private val LocalSign = staticCompositionLocalOf { SignPalette.Blue }

/** A road sign: its colour is the state. [onDarkIcons] says whether the system bar icons must be dark. */
@Composable
fun SignScreen(state: SmokeTestUiState, version: String, actions: SignActions, onDarkIcons: (Boolean) -> Unit = {}) {
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) }
    var dimmed by remember { mutableStateOf(false) }
    var shift by remember { mutableIntStateOf(0) }

    val phase = signPhase(state)
    val colour = if (dimmed || showDetails) SignColour.BLACK else phase.colour
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    // Both timers stop with the screen. A new state lights the sign again, so that orange is not missed.
    LaunchedEffect(phase, touches) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            dimmed = false
            if (phase.colour != SignColour.BLACK) {
                delay(DIM_AFTER_MS)
                dimmed = true
            }
        }
    }
    LaunchedEffect(colour == SignColour.BLACK) {
        if (colour != SignColour.BLACK) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(BURN_IN_STEP_MS)
                shift++
            }
        }
    }
    SideEffect { onDarkIcons(colour == SignColour.ORANGE) }
    BackHandler(enabled = showDetails) { showDetails = false }

    SignFrame(
        palette = when {
            showDetails -> SignPalette.Details
            colour == SignColour.BLACK -> SignPalette.Black
            colour == SignColour.ORANGE -> SignPalette.Orange
            else -> SignPalette.Blue
        },
        shift = if (colour == SignColour.BLACK) burnInShift(shift) else 0 to 0,
        title = if (showDetails) "Details" else "tesmaps",
        tab = if (showDetails) "Close" else "Details",
        onTab = { showDetails = !showDetails },
        modifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touches++
            }
        },
    ) {
        if (showDetails) DetailsPanel(state, version, actions) else PhasePanel(phase, state, actions) { showDetails = true }
    }
}

@Composable
private fun SignFrame(
    palette: SignPalette,
    shift: Pair<Int, Int>,
    title: String,
    tab: String,
    onTab: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalSign provides palette) {
        Column(
            modifier
                .fillMaxSize()
                .background(palette.sign)
                .safeDrawingPadding()
                .graphicsLayer {
                    translationX = shift.first.dp.toPx()
                    translationY = shift.second.dp.toPx()
                }
                .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 23.dp, end = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Label(title, SignType.Name, Modifier.padding(top = 2.dp))
                val shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
                Box(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clip(shape)
                        .then(
                            if (palette.filled) Modifier.background(palette.legend)
                            else Modifier.border(2.dp, palette.edge, shape),
                        )
                        .clickable(role = Role.Button, onClick = onTab)
                        .padding(start = 18.dp, end = 18.dp, top = 11.dp, bottom = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Label(tab, SignType.Tab, onPlate = palette.filled)
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .border(3.dp, palette.edge, RoundedCornerShape(26.dp))
                    .padding(3.dp)
                    .clip(RoundedCornerShape(23.dp)),
            ) { content() }
        }
    }
}

@Composable
private fun PhasePanel(phase: SignPhase, state: SmokeTestUiState, actions: SignActions, openDetails: () -> Unit) {
    when (phase) {
        SignPhase.READY -> Panel(
            top = {
                Headline("Ready to start")
                if (state.stoppedWithoutCar) {
                    Paragraph("Stopped after ${CarWait.STOP_AFTER_MS / 60_000} minutes without the car.")
                }
                Paragraph("Connect the car to this phone’s hotspot, then start.")
            },
            bottom = {
                SourceAndConnection(state, openDetails)
                Plate("Start streaming", actions.toggleServer)
            },
        )

        SignPhase.WAITING -> Panel(
            top = {
                Headline("Waiting for the car")
                Paragraph("In the car’s browser, open")
                Label(state.targetUrl.removePrefix("https://").trimEnd('/'), SignType.Address)
                if (!state.virtualIpPreset.requiresVpn) Paragraph("Phone address: ${state.resolvedHostIp}")
                val code = PairingCodeGenerator.formatForDisplay(state.pairingCode).replace(' ', '\n')
                Label(code, SignType.Code, Modifier.padding(top = 22.dp))
            },
            bottom = {
                SourceAndConnection(state, openDetails)
                Plate("Stop streaming", actions.toggleServer)
            },
        )

        SignPhase.CONNECTED -> ConnectedPanel(state, actions, openDetails)

        SignPhase.LOST -> {
            val other = if (state.transportMode == TransportMode.WEBTRANSPORT) TransportMode.WEBSOCKET else TransportMode.WEBTRANSPORT
            Panel(
                top = {
                    Headline("Connection lost")
                    Paragraph("Check that the car is still on this phone’s hotspot, then reload the page.")
                    Paragraph("Still nothing? Switch from ${state.transportMode.short} to ${other.short}.")
                },
                bottom = {
                    WideChoice("Stop streaming", actions.toggleServer)
                    Plate("Switch to ${other.short}") { actions.selectTransport(other) }
                },
            )
        }

        SignPhase.VPN_BLOCKED -> Panel(
            top = {
                Headline(
                    if (state.vpnBlock == VpnFailureDiagnostic.Cause.ACTIVE_OR_ALWAYS_ON_VPN) "Another VPN is on" else "VPN is blocked",
                )
                state.statusDetail?.let { Paragraph(it) }
            },
            bottom = {
                WideChoice("Start without VPN", actions.startWithoutVpn)
                Plate("Open VPN settings", actions.openVpnSettings)
            },
        )

        SignPhase.PROBLEM -> Panel(
            top = {
                Headline(if (state.isServerRunning) "Not working" else "Could not start")
                val pageError = state.lastSmokeResult.takeIf { state.webStage == StageHealth.ERROR }
                (pageError ?: state.statusDetail)?.let { Paragraph(it) }
            },
            bottom = { Plate(if (state.isServerRunning) "Stop streaming" else "Start streaming", actions.toggleServer) },
        )
    }
}

@Composable
private fun ConnectedPanel(state: SmokeTestUiState, actions: SignActions, openDetails: () -> Unit) {
    val androidAuto = state.videoSource == VideoSourceKind.ANDROID_AUTO
    val closed = androidAuto && state.videoStage == StageHealth.OFF
    Panel(
        top = {
            if (state.videoStage == StageHealth.OK) Arrow()
            when (state.videoStage) {
                StageHealth.OK -> {
                    Headline("On the car screen")
                    Paragraph("Lock the phone to save the most battery. Streaming continues.")
                }
                StageHealth.PENDING -> {
                    Headline("Starting the picture")
                    Paragraph("The car is connected.")
                }
                StageHealth.OFF -> {
                    Headline("Android Auto is closed")
                    Paragraph("The car is still connected.")
                }
                StageHealth.ERROR -> {
                    Headline("No picture")
                    state.statusDetail?.let { Paragraph(it) }
                    if (androidAuto) Paragraph("In Android Auto settings, open ⋮ and tap Start head unit server.")
                }
            }
        },
        bottom = {
            Choices(
                "Picture" to pictureLabel(state.videoSource, state.videoPreset, state.videoStage, state.videoSentFps),
                "Connection" to (state.connectedOver?.short ?: "Waiting"),
                openDetails,
            )
            if (closed) WideChoice("Start Android Auto") { actions.selectSource(VideoSourceKind.ANDROID_AUTO) }
            Plate("Stop streaming", actions.toggleServer)
        },
    )
}

@Composable
private fun SourceAndConnection(state: SmokeTestUiState, openDetails: () -> Unit) =
    Choices("Show" to state.videoSource.label, "Connection" to state.transportMode.short, openDetails)

private enum class Setting { SOURCE, CONNECTION, RESOLUTION, ADDRESS, FLAGS }

@Composable
private fun DetailsPanel(state: SmokeTestUiState, version: String, actions: SignActions) {
    var open by remember { mutableStateOf<Setting?>(null) }
    var confirmNewCode by remember { mutableStateOf(false) }
    val toggle = { setting: Setting -> open = if (open == setting) null else setting }

    Panel(
        horizontal = 18,
        topPadding = 18,
        top = {
            Section("Stream", first = true)
            SettingRow("Show", state.videoSource.label, open == Setting.SOURCE, { toggle(Setting.SOURCE) }) {
                VideoSourceKind.entries.forEach { Option(it.label, it == state.videoSource) { open = null; actions.selectSource(it) } }
            }
            SettingRow("Connection", state.transportMode.short, open == Setting.CONNECTION, { toggle(Setting.CONNECTION) }) {
                TransportMode.entries.forEach { Option(it.label, it == state.transportMode) { open = null; actions.selectTransport(it) } }
            }
            SettingRow("Resolution", state.videoPreset.label, open == Setting.RESOLUTION, { toggle(Setting.RESOLUTION) }) {
                VideoPreset.entries.forEach { Option(it.label, it == state.videoPreset) { open = null; actions.selectResolution(it) } }
            }
            if (state.isServerRunning) {
                ValueRow("Phone address", state.resolvedHostIp)
            } else {
                SettingRow("Phone address", state.virtualIpPreset.short, open == Setting.ADDRESS, { toggle(Setting.ADDRESS) }) {
                    VirtualIpPreset.entries.forEach {
                        val note = if (it.requiresVpn && it != VirtualIpPreset.DEFAULT) " (Android blocks it)" else ""
                        Option(it.short + note, it == state.virtualIpPreset) { open = null; actions.selectAddress(it) }
                    }
                }
            }
            // Several can be on, so choosing one does not close the list.
            SettingRow(
                "Try changes",
                if (state.flags.isEmpty()) "All off" else "${state.flags.size} on",
                open == Setting.FLAGS,
                { toggle(Setting.FLAGS) },
                close = "Done",
            ) {
                Flag.entries.forEach { flag ->
                    val on = flag in state.flags
                    Option("${flag.label}: ${if (on) "on" else "off"}", on, role = Role.Checkbox) {
                        actions.setFlag(flag, !on)
                    }
                }
            }
            DetailRow("Pause before voice prompts") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RowButton("−") { actions.changeVoicePause((state.hfpPaddingMs - PAUSE_STEP_MS).coerceAtLeast(HfpScoAudioManager.MIN_PADDING_MS)) }
                    Label("${state.hfpPaddingMs} ms", SignType.RowValue)
                    RowButton("+") { actions.changeVoicePause((state.hfpPaddingMs + PAUSE_STEP_MS).coerceAtMost(HfpScoAudioManager.MAX_PADDING_MS)) }
                }
            }
            ButtonRow("Pairing code", "Copy", actions.copyPairingCode)
            if (state.isServerRunning) {
                ValueRow("New pairing code", "Stop first")
            } else {
                ButtonRow("New pairing code", if (confirmNewCode) "Replace it?" else "Make new") {
                    if (confirmNewCode) actions.newPairingCode()
                    confirmNewCode = !confirmNewCode
                }
            }

            Section("Tests")
            ButtonRow("Sound in the car’s browser", if (state.isWebAudioTestRunning) "Playing" else "Play", actions.testWebAudio)
            ButtonRow("Sound over Bluetooth", if (state.isHfpTestRunning) "Playing" else "Play", actions.testBluetoothAudio)
            ButtonRow("Phone microphone", micButton(state, "Pixel Built-in Mic"), actions.testPhoneMicrophone)
            ButtonRow("Car microphone", micButton(state, "BT HFP SCO Mic"), actions.testCarMicrophone)
            ButtonRow("Frozen picture", "Refresh", actions.refreshPicture)
            if (state.lastSmokeResult != "Idle") Label(state.lastSmokeResult, SignType.Note, Modifier.padding(vertical = 6.dp))

            Section("Health")
            ValueRow("Delay", state.browserRttMs?.let { "${it.toInt()} ms" } ?: "No car")
            ValueRow("Dropped frames", state.videoDrops.toString())
            ValueRow("Memory", if (state.pssMb > 0) "${state.pssMb.toInt()} MB" else "Not measured")
            ValueRow("Version", version)
            state.statusDetail?.let { Label(it, SignType.Note, Modifier.padding(vertical = 6.dp)) }
        },
        bottom = { Plate("Export report", actions.exportReport) },
    )
}

private const val PAUSE_STEP_MS = 50

private fun micButton(state: SmokeTestUiState, name: String) = if (state.activeMicModeLabel == name) "Stop" else "Test"

private val TransportMode.short get() = if (this == TransportMode.WEBTRANSPORT) "UDP" else "TCP"

private val VirtualIpPreset.short get() = if (requiresVpn) ip else "Hotspot, no VPN"

/** [bottom] sits at the lower edge. The panel scrolls if both do not fit. */
@Composable
private fun Panel(
    horizontal: Int = 20,
    topPadding: Int = 26,
    top: @Composable ColumnScope.() -> Unit,
    bottom: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .fillMaxWidth()
                .heightIn(min = height)
                .padding(start = horizontal.dp, end = horizontal.dp, top = topPadding.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.fillMaxWidth(), content = top)
            Column(
                Modifier.fillMaxWidth().padding(top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = bottom,
            )
        }
    }
}

@Composable
private fun Label(text: String, style: TextStyle, modifier: Modifier = Modifier, onPlate: Boolean = false) {
    val sign = LocalSign.current
    BasicText(text, modifier, style.copy(color = if (onPlate) sign.sign else sign.legend))
}

@Composable
private fun Headline(text: String) =
    Label(text, SignType.Headline.copy(lineBreak = LineBreak.Heading), Modifier.semantics { heading() })

@Composable
private fun Paragraph(text: String) =
    Label(text, SignType.Body.copy(lineBreak = LineBreak.Paragraph), Modifier.padding(top = 14.dp))

@Composable
private fun Choices(first: Pair<String, String>, second: Pair<String, String>, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(first to 1.35f, second to 1f).forEach { (choice, weight) ->
            Column(
                Modifier
                    .weight(weight)
                    .fillMaxHeight()
                    .outlined(14, onClick)
                    .padding(start = 14.dp, end = 14.dp, top = 11.dp, bottom = 7.dp),
            ) {
                Label(choice.first, SignType.ChoiceLabel)
                Label(choice.second, SignType.Choice)
            }
        }
    }
}

@Composable
private fun WideChoice(text: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).outlined(14, onClick).padding(top = 3.dp), Alignment.Center) {
        Label(text, SignType.Plate)
    }
}

@Composable
private fun Plate(text: String, onClick: () -> Unit) {
    val sign = LocalSign.current
    if (!sign.filled) return WideChoice(text, onClick)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(sign.legend)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(top = 3.dp),
        Alignment.Center,
    ) { Label(text, SignType.Plate, onPlate = true) }
}

@Composable
private fun Modifier.outlined(radius: Int, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return clip(shape).border(2.dp, LocalSign.current.edge, shape).clickable(role = Role.Button, onClick = onClick)
}

@Composable
private fun Section(text: String, first: Boolean = false) =
    Label(text, SignType.Section, Modifier.padding(top = if (first) 0.dp else 14.dp).semantics { heading() })

@Composable
private fun DetailRow(name: String, value: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(name, SignType.Row, Modifier.weight(1f))
        value()
    }
}

@Composable
private fun ValueRow(name: String, value: String) = DetailRow(name) { Label(value, SignType.RowValue) }

@Composable
private fun ButtonRow(name: String, button: String, onClick: () -> Unit) = DetailRow(name) { RowButton(button, onClick) }

/** The outline is 38 dp high as designed, but the touch area is the full row. */
@Composable
private fun RowButton(text: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier.heightIn(min = 48.dp).clip(shape).clickable(role = Role.Button, onClick = onClick),
        Alignment.Center,
    ) {
        Label(
            text,
            SignType.RowValue,
            Modifier.border(2.dp, LocalSign.current.edge, shape).padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 6.dp),
        )
    }
}

@Composable
private fun SettingRow(
    name: String,
    value: String,
    open: Boolean,
    onToggle: () -> Unit,
    close: String = "Cancel",
    options: @Composable () -> Unit,
) {
    ButtonRow(name, if (open) close else value, onToggle)
    if (open) Column(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(6.dp)) { options() }
}

@Composable
private fun Option(text: String, selected: Boolean, role: Role = Role.RadioButton, onClick: () -> Unit) {
    val sign = LocalSign.current
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .border(2.dp, if (selected) sign.legend else sign.edge, shape)
            .clickable(role = role, onClick = onClick)
            .padding(start = 14.dp, end = 14.dp, top = 3.dp),
        Alignment.CenterStart,
    ) { Label(text, SignType.RowValue) }
}

/** Straight-ahead arrow, drawn on a 72 x 88 grid. */
@Composable
private fun Arrow() {
    val colour = LocalSign.current.legend
    Canvas(Modifier.padding(top = 2.dp).size(72.dp, 88.dp)) {
        val path = Path().apply {
            moveTo(36f, 0f)
            listOf(72f to 40f, 60f to 40f, 45f to 25f, 45f to 88f, 27f to 88f, 27f to 25f, 12f to 40f, 0f to 40f)
                .forEach { (x, y) -> lineTo(x, y) }
            close()
        }
        scale(size.width / 72f, pivot = Offset.Zero) { drawPath(path, colour, style = Stroke(3f, join = StrokeJoin.Round)) }
    }
    Spacer(Modifier.height(22.dp))
}
