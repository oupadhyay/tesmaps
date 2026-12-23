package com.tesmaps.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tesmaps.app.PairingCodeGenerator
import com.tesmaps.app.SmokeTestUiState
import com.tesmaps.app.StageHealth
import com.tesmaps.app.VideoPreset
import com.tesmaps.app.VideoSourceKind
import com.tesmaps.app.ui.theme.TesmapsColors
import com.tesmaps.audio.HfpScoAudioManager
import com.tesmaps.net.TransportMode
import com.tesmaps.net.VirtualIpPreset
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SmokeTestScreen(
    state: SmokeTestUiState,
    onToggleServer: () -> Unit,
    onCopyPairingCode: () -> Unit,
    onRegeneratePairingCode: () -> Unit,
    onSelectVirtualIp: (VirtualIpPreset) -> Unit,
    onSelectVideoPreset: (VideoPreset) -> Unit,
    onSelectTransport: (TransportMode) -> Unit,
    onSelectVideoSource: (VideoSourceKind) -> Unit,
    onChangeHfpPadding: (Int) -> Unit,
    onTestWebAudio: () -> Unit,
    onTestHfpSco: () -> Unit,
    onTestMicSco: () -> Unit,
    onTestMicPixel: () -> Unit,
    onForceIdr: () -> Unit,
    onExportTelemetry: () -> Unit,
    onOpenVpnSettings: () -> Unit,
    onSwitchToHotspotMode: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = TesmapsColors.Background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeaderBar(state = state)

            PairingCard(
                pairingCode = state.pairingCode,
                targetUrl = state.targetUrl,
                hostLabel = state.resolvedHostLabel,
                certSummary = state.certSummary,
                isNativeLoaded = state.isNativeLibraryLoaded,
                isServerRunning = state.isServerRunning,
                onCopy = onCopyPairingCode,
                onRegenerate = onRegeneratePairingCode,
            )

            PrimaryServerButton(
                isRunning = state.isServerRunning,
                onClick = onToggleServer,
            )

            StatusStripCard(
                state = state,
                onOpenVpnSettings = onOpenVpnSettings,
                onSwitchToHotspotMode = onSwitchToHotspotMode,
            )

            ConfigCard(
                virtualIpPreset = state.virtualIpPreset,
                videoPreset = state.videoPreset,
                transportMode = state.transportMode,
                videoSource = state.videoSource,
                hfpPaddingMs = state.hfpPaddingMs,
                isServerRunning = state.isServerRunning,
                onSelectVirtualIp = onSelectVirtualIp,
                onSelectVideoPreset = onSelectVideoPreset,
                onSelectTransport = onSelectTransport,
                onSelectVideoSource = onSelectVideoSource,
                onChangeHfpPadding = onChangeHfpPadding,
            )

            Phase0ActionsCard(
                state = state,
                onTestWebAudio = onTestWebAudio,
                onTestHfpSco = onTestHfpSco,
                onTestMicSco = onTestMicSco,
                onTestMicPixel = onTestMicPixel,
                onForceIdr = onForceIdr,
                onExportTelemetry = onExportTelemetry,
            )

            MetricsCard(state = state)

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun HeaderBar(state: SmokeTestUiState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                text = "tesmaps",
                color = TesmapsColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.5).sp,
            )
            Text(
                text = "Phase 0 Hardware Smoke Test",
                color = TesmapsColors.TextSecondary,
                fontSize = 12.sp,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(TesmapsColors.Surface)
                .border(1.dp, TesmapsColors.Hairline, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            StatusDot(
                health = when {
                    state.clientStage == StageHealth.OK -> StageHealth.OK
                    state.isServerRunning -> StageHealth.PENDING
                    else -> StageHealth.OFF
                }
            )
            Text(
                text = when {
                    state.clientStage == StageHealth.OK -> "CONNECTED"
                    state.isServerRunning -> "LISTENING"
                    else -> "STANDBY"
                },
                color = TesmapsColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun PairingCard(
    pairingCode: String,
    targetUrl: String,
    hostLabel: String,
    certSummary: String,
    isNativeLoaded: Boolean,
    isServerRunning: Boolean,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit,
) {
    HairlineCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("PAIRING CODE")
            Text(
                text = targetUrl.removePrefix("https://").trimEnd('/'),
                color = TesmapsColors.AccentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = PairingCodeGenerator.formatForDisplay(pairingCode),
                color = TesmapsColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactOutlineButton(text = "Copy", onClick = onCopy)
                CompactOutlineButton(
                    text = "New",
                    enabled = !isServerRunning,
                    onClick = onRegenerate,
                )
            }
        }

        if (certSummary.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusDot(if (isNativeLoaded) StageHealth.OK else StageHealth.PENDING)
                Text(
                    text = "$hostLabel:4433  |  $certSummary",
                    color = TesmapsColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PrimaryServerButton(
    isRunning: Boolean,
    onClick: () -> Unit,
) {
    if (isRunning) {
        OutlinedButton(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, TesmapsColors.StatusRed),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = TesmapsColors.Surface,
                contentColor = TesmapsColors.StatusRed,
            ),
        ) {
            Text(
                text = "Stop Smoke Server",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    } else {
        Button(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = TesmapsColors.AccentBlue,
                contentColor = Color.White,
            ),
        ) {
            Text(
                text = "Start Smoke Server",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusStripCard(
    state: SmokeTestUiState,
    onOpenVpnSettings: () -> Unit,
    onSwitchToHotspotMode: () -> Unit,
) {
    HairlineCard {
        SectionLabel("PIPELINE STATUS")
        Spacer(modifier = Modifier.height(10.dp))
        val transportChipLabel = if (state.virtualIpPreset.requiresVpn) {
            "VPN (${state.resolvedHostIp})"
        } else {
            val host = state.resolvedHostIp.ifBlank { "No IP" }
            "Direct ($host)"
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StageChip(transportChipLabel, state.vpnStage)
            StageChip("WebTransport :4433", state.wtStage)
            StageChip("Web + wss :8443", state.webStage)
            StageChip("Tesla Client", state.clientStage)
            StageChip("${state.videoSource.label} ${state.videoPreset.label}", state.videoStage)
            StageChip("Audio/SCO", state.audioStage)
        }
        val detail = state.statusDetail
        if (!detail.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(thickness = 1.dp, color = TesmapsColors.Hairline)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = detail,
                color = TesmapsColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (state.showVpnRecoveryActions && !state.isServerRunning) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionGridButton(
                    label = "Open VPN Settings",
                    active = false,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenVpnSettings,
                )
                ActionGridButton(
                    label = "Use Hotspot (No VPN)",
                    active = true,
                    modifier = Modifier.weight(1f),
                    onClick = onSwitchToHotspotMode,
                )
            }
        }
    }
}

@Composable
private fun StageChip(label: String, health: StageHealth) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(TesmapsColors.Background)
            .border(1.dp, TesmapsColors.Hairline, RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        StatusDot(health)
        Text(
            text = label,
            color = TesmapsColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun ConfigCard(
    virtualIpPreset: VirtualIpPreset,
    videoPreset: VideoPreset,
    transportMode: TransportMode,
    videoSource: VideoSourceKind,
    hfpPaddingMs: Int,
    isServerRunning: Boolean,
    onSelectVirtualIp: (VirtualIpPreset) -> Unit,
    onSelectVideoPreset: (VideoPreset) -> Unit,
    onSelectTransport: (TransportMode) -> Unit,
    onSelectVideoSource: (VideoSourceKind) -> Unit,
    onChangeHfpPadding: (Int) -> Unit,
) {
    HairlineCard {
        SectionLabel("CONFIGURATION")
        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = if (isServerRunning) "Host Mode (stop server to change)" else "Host / Virtual IP Preset",
            color = TesmapsColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(modifier = Modifier.height(6.dp))
        val vpnPresets = VirtualIpPreset.entries.filter { it.requiresVpn }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            vpnPresets.forEach { preset ->
                SegmentedOption(
                    label = preset.label,
                    selected = preset == virtualIpPreset,
                    enabled = !isServerRunning,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectVirtualIp(preset) },
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        SegmentedOption(
            label = "Hotspot (No VPN) — Direct Pixel IP",
            selected = virtualIpPreset == VirtualIpPreset.DIRECT_HOTSPOT,
            enabled = !isServerRunning,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onSelectVirtualIp(VirtualIpPreset.DIRECT_HOTSPOT) },
        )

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Video Source (can change while running)",
            color = TesmapsColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VideoSourceKind.entries.forEach { source ->
                SegmentedOption(
                    label = source.label,
                    selected = source == videoSource,
                    enabled = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectVideoSource(source) },
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Stream Transport (can change while running)",
            color = TesmapsColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TransportMode.entries.forEach { mode ->
                SegmentedOption(
                    label = mode.label,
                    selected = mode == transportMode,
                    enabled = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectTransport(mode) },
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Video Resolution",
            color = TesmapsColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VideoPreset.entries.forEach { preset ->
                SegmentedOption(
                    label = preset.label,
                    selected = preset == videoPreset,
                    enabled = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectVideoPreset(preset) },
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "HFP Leading-Silence Padding",
                color = TesmapsColors.TextSecondary,
                fontSize = 12.sp,
            )
            Text(
                text = "$hfpPaddingMs ms",
                color = TesmapsColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        Slider(
            value = hfpPaddingMs.toFloat(),
            onValueChange = { raw ->
                val snapped = ((raw / 50f).roundToInt() * 50)
                    .coerceIn(HfpScoAudioManager.MIN_PADDING_MS, HfpScoAudioManager.MAX_PADDING_MS)
                onChangeHfpPadding(snapped)
            },
            valueRange = HfpScoAudioManager.MIN_PADDING_MS.toFloat()..HfpScoAudioManager.MAX_PADDING_MS.toFloat(),
            steps = 15, // 0, 50, 100 ... 800 ms
            colors = SliderDefaults.colors(
                thumbColor = TesmapsColors.AccentBlue,
                activeTrackColor = TesmapsColors.AccentBlue,
                inactiveTrackColor = TesmapsColors.Hairline,
            ),
        )
    }
}

@Composable
private fun Phase0ActionsCard(
    state: SmokeTestUiState,
    onTestWebAudio: () -> Unit,
    onTestHfpSco: () -> Unit,
    onTestMicSco: () -> Unit,
    onTestMicPixel: () -> Unit,
    onForceIdr: () -> Unit,
    onExportTelemetry: () -> Unit,
) {
    HairlineCard {
        SectionLabel("PHASE 0 LIVE TESTS")
        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionGridButton(
                label = if (state.isWebAudioTestRunning) "3a: Streaming..." else "Test 3a: WebAudio Clip",
                active = state.isWebAudioTestRunning,
                modifier = Modifier.weight(1f),
                onClick = onTestWebAudio,
            )
            ActionGridButton(
                label = if (state.isHfpTestRunning) "3b: Playing SCO..." else "Test 3b: BT HFP SCO Clip",
                active = state.isHfpTestRunning,
                modifier = Modifier.weight(1f),
                onClick = onTestHfpSco,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val scoMicActive = state.activeMicModeLabel == "BT HFP SCO Mic"
            val pixelMicActive = state.activeMicModeLabel == "Pixel Built-in Mic"
            ActionGridButton(
                label = if (scoMicActive) "Stop Mic (SCO)" else "Test Mic (SCO)",
                active = scoMicActive,
                modifier = Modifier.weight(1f),
                onClick = onTestMicSco,
            )
            ActionGridButton(
                label = if (pixelMicActive) "Stop Mic (Pixel)" else "Test Mic (Pixel)",
                active = pixelMicActive,
                modifier = Modifier.weight(1f),
                onClick = onTestMicPixel,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionGridButton(
                label = "Force IDR",
                active = false,
                modifier = Modifier.weight(1f),
                onClick = onForceIdr,
            )
            ActionGridButton(
                label = "Export Telemetry JSONL",
                active = false,
                modifier = Modifier.weight(1f),
                onClick = onExportTelemetry,
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(thickness = 1.dp, color = TesmapsColors.Hairline)
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = state.lastSmokeResult,
            color = TesmapsColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MetricsCard(state: SmokeTestUiState) {
    HairlineCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("LIVE METRICS (1 HZ)")
            val rtt = state.browserRttMs?.let { String.format(Locale.US, "RTT %.1f ms", it) } ?: "RTT --"
            val batt = if (state.batteryPct >= 0) "BAT ${state.batteryPct}%" else "BAT --"
            val locks = buildString {
                append(if (state.wakeLockHeld) "WL " else "")
                append(if (state.wifiLockHeld) "WIFI" else "")
                if (isEmpty()) append("NO LOCKS")
            }.trim()
            Text(
                text = "$rtt  |  $batt  |  $locks",
                color = TesmapsColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricCell(
                label = "FPS (TX / ENC)",
                value = "${state.videoSentFps} / ${state.videoEncodedFps}",
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "DROPS",
                value = state.videoDrops.toString(),
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "SCO LATENCY",
                value = if (state.scoLatencyMs >= 0L) "${state.scoLatencyMs} ms" else "--",
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricCell(
                label = "MIC RMS",
                value = if (state.micRmsDbfs > -95.9) {
                    String.format(Locale.US, "%.1f dB", state.micRmsDbfs)
                } else {
                    "--"
                },
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "HEAP / PSS MB",
                value = String.format(Locale.US, "%.0f / %.0f", state.jvmHeapMb, state.pssMb),
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "LAST TOUCH",
                value = state.lastTouchSummary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(TesmapsColors.Background)
            .border(1.dp, TesmapsColors.Hairline, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = TesmapsColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            color = TesmapsColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HairlineCard(
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(TesmapsColors.Surface)
            .border(1.dp, TesmapsColors.Hairline, RoundedCornerShape(8.dp))
            .padding(14.dp),
    ) {
        content()
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = TesmapsColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
    )
}

@Composable
private fun StatusDot(health: StageHealth) {
    val color = when (health) {
        StageHealth.OK -> TesmapsColors.StatusGreen
        StageHealth.PENDING -> TesmapsColors.StatusAmber
        StageHealth.ERROR -> TesmapsColors.StatusRed
        StageHealth.OFF -> TesmapsColors.StatusOff
    }
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun SegmentedOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val borderColor = if (selected) TesmapsColors.AccentBlue else TesmapsColors.Hairline
    val bgColor = if (selected) TesmapsColors.AccentBlue.copy(alpha = 0.16f) else TesmapsColors.Background
    val textColor = when {
        !enabled && !selected -> TesmapsColors.TextMuted
        selected -> TesmapsColors.TextPrimary
        else -> TesmapsColors.TextSecondary
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun CompactOutlineButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(TesmapsColors.Background)
            .border(1.dp, TesmapsColors.Hairline, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            color = if (enabled) TesmapsColors.TextPrimary else TesmapsColors.TextMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun ActionGridButton(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val borderColor = if (active) TesmapsColors.AccentBlue else TesmapsColors.Hairline
    val bgColor = if (active) TesmapsColors.AccentBlue.copy(alpha = 0.18f) else TesmapsColors.Background
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = TesmapsColors.TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
