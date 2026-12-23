import {
  buildWebTransportCertHashes,
  normalizeSecret
} from "../crypto/cert.ts";
import type { AudioStatsSnapshot } from "../audio/worklet.ts";
import { webSocketUrl, type TransportMode } from "../net/mode.ts";
import {
  HOST_PRESETS,
  isValidIpv4,
  isValidPort,
  type ClientSettings
} from "../net/storage.ts";
import type { TransportStatusInfo } from "../net/transport.ts";
import type {
  AudioMode,
  SmokeCommandName,
  ThemeMode,
  VideoPreset
} from "../protocol/wire.ts";
import type { MarkEntry, SmokeEventRecord } from "../telemetry/collector.ts";
import type { VideoStatsSnapshot } from "../video/decoder.ts";

export interface HudCallbacks {
  onConnectToggle: () => void;
  onReconnect: () => void;
  onForceIdr: () => void;
  onSavePairing: (next: { secret: string; host: string; port: number }) => void;
  onAudioModeChange: (mode: AudioMode) => void;
  onVideoPresetChange: (preset: VideoPreset) => void;
  onThemeChange: (theme: ThemeMode) => void;
  onTelemetryToggle: (visible: boolean) => void;
  onTouchDotsToggle: (visible: boolean) => void;
  onMark: () => MarkEntry;
  onSmokeCommand: (cmd: Exclude<SmokeCommandName, "set_video">) => void;
  onDownloadReport: () => void;
  onUnlockAudio: () => void;
}

const AUTO_COLLAPSE_MS = 4000;

export class TesmapsHud {
  private readonly callbacks: HudCallbacks;
  private settings: ClientSettings;
  private expanded = false;
  private modalOpen = false;
  private collapseTimer: number | null = null;
  private isConnected = false;

  // Root containers
  private readonly standbyStage: HTMLDivElement;
  private readonly standbyDot: HTMLSpanElement;
  private readonly standbyTitle: HTMLHeadingElement;
  private readonly standbyTarget: HTMLDivElement;
  private readonly standbyDetail: HTMLParagraphElement;
  private readonly standbyConnectBtn: HTMLButtonElement;
  private readonly standbyPairBtn: HTMLButtonElement;

  private readonly telemetryEl: HTMLElement;
  private readonly telLinkVal: HTMLSpanElement;
  private readonly telVideoVal: HTMLSpanElement;
  private readonly telAudioVal: HTMLSpanElement;
  private readonly telCertVal: HTMLSpanElement;
  private readonly telMarksVal: HTMLSpanElement;
  private readonly telSmokeVal: HTMLSpanElement;

  private readonly audioUnlockBanner: HTMLDivElement;

  private readonly hudPill: HTMLButtonElement;
  private readonly pillDot: HTMLSpanElement;
  private readonly pillLabel: HTMLSpanElement;

  private readonly hudPanel: HTMLElement;
  private readonly panelDot: HTMLSpanElement;
  private readonly panelTitle: HTMLSpanElement;
  private readonly panelSub: HTMLSpanElement;
  private readonly connectBtn: HTMLButtonElement;
  private readonly reconnectBtn: HTMLButtonElement;
  private readonly idrBtn: HTMLButtonElement;
  private readonly telemetryBtn: HTMLButtonElement;
  private readonly touchDotsBtn: HTMLButtonElement;
  private readonly markBtn: HTMLButtonElement;
  private readonly smokeReadout: HTMLDivElement;
  private readonly smokeButtons: HTMLButtonElement[] = [];

  private readonly audioModeBtns = new Map<AudioMode, HTMLButtonElement>();
  private readonly videoPresetBtns = new Map<VideoPreset, HTMLButtonElement>();
  private readonly themeBtns = new Map<ThemeMode, HTMLButtonElement>();

  // Pairing Modal
  private readonly modalBackdrop: HTMLDivElement;
  private readonly modalForm: HTMLFormElement;
  private readonly codeInput: HTMLInputElement;
  private readonly hostInput: HTMLInputElement;
  private readonly portInput: HTMLInputElement;
  private readonly certPreviewEpoch: HTMLSpanElement;
  private readonly certPreviewHash: HTMLSpanElement;
  private readonly modalError: HTMLDivElement;
  private readonly modalCancelBtn: HTMLButtonElement;
  private readonly hostChipBtns: HTMLButtonElement[] = [];

  constructor(
    mountRoot: HTMLElement,
    initialSettings: ClientSettings,
    callbacks: HudCallbacks
  ) {
    this.callbacks = callbacks;
    this.settings = { ...initialSettings };

    // 1. Standby stage
    this.standbyStage = el("div", "standby-stage");
    const standbyCard = el("div", "standby-card");
    const standbyHeader = el("div", "standby-header");
    this.standbyDot = el("span", "status-dot");
    this.standbyDot.dataset.state = "disconnected";
    this.standbyTitle = el("h1", "standby-title");
    this.standbyTitle.textContent = "tesmaps";
    standbyHeader.append(this.standbyDot, this.standbyTitle);

    this.standbyTarget = el("div", "standby-target mono");
    this.standbyDetail = el("p", "standby-detail");
    this.standbyDetail.textContent = "Ready to pair with Pixel host";

    const standbyActions = el("div", "standby-actions");
    this.standbyConnectBtn = makeBtn("Connect", "btn btn-primary btn-grow", () => {
      this.callbacks.onConnectToggle();
    });
    this.standbyPairBtn = makeBtn("Pairing & Host", "btn btn-grow", () => {
      this.openPairingModal();
    });
    standbyActions.append(this.standbyConnectBtn, this.standbyPairBtn);

    standbyCard.append(standbyHeader, this.standbyTarget, this.standbyDetail, standbyActions);
    this.standbyStage.append(standbyCard);

    // 2. Top-left Telemetry Overlay
    this.telemetryEl = el("aside", "telemetry-overlay mono");
    this.telemetryEl.setAttribute("aria-label", "Live telemetry");
    this.telemetryEl.hidden = !this.settings.telemetryVisible;

    this.telLinkVal = this.addTelemetryRow(this.telemetryEl, "LINK");
    this.telVideoVal = this.addTelemetryRow(this.telemetryEl, "VIDEO");
    this.telAudioVal = this.addTelemetryRow(this.telemetryEl, "AUDIO");
    this.telCertVal = this.addTelemetryRow(this.telemetryEl, "CERT");
    this.telMarksVal = this.addTelemetryRow(this.telemetryEl, "MARKS");
    this.telSmokeVal = this.addTelemetryRow(this.telemetryEl, "SMOKE");

    // 3. Audio Unlock Banner
    this.audioUnlockBanner = el("div", "audio-unlock-banner");
    this.audioUnlockBanner.hidden = true;
    const unlockBtn = makeBtn("Enable Browser Audio", "btn btn-primary", () => {
      this.callbacks.onUnlockAudio();
    });
    this.audioUnlockBanner.append(unlockBtn);

    // 4. Top-right HUD Pill + Expanded Panel
    const hudRoot = el("div", "hud-root");
    hudRoot.addEventListener("pointerdown", () => this.bumpIdleTimer());

    this.hudPill = el("button", "hud-pill tabular");
    this.hudPill.type = "button";
    this.hudPill.setAttribute("aria-label", "Open tesmaps controls");
    this.hudPill.setAttribute("aria-expanded", "false");
    this.pillDot = el("span", "status-dot");
    this.pillDot.dataset.state = "disconnected";
    this.pillLabel = el("span");
    this.pillLabel.textContent = "Offline";
    const pillIcon = createChevronSvg(false);
    this.hudPill.append(this.pillDot, this.pillLabel, pillIcon);
    this.hudPill.addEventListener("click", () => {
      this.setExpanded(true);
    });

    this.hudPanel = el("section", "hud-panel");
    this.hudPanel.setAttribute("aria-label", "tesmaps HUD controls");
    this.hudPanel.hidden = true;

    // Header
    const hudHeader = el("div", "hud-header");
    const hdrStatus = el("div", "hud-header-status");
    this.panelDot = el("span", "status-dot");
    this.panelDot.dataset.state = "disconnected";
    const hdrText = el("div", "hud-header-text");
    this.panelTitle = el("span", "hud-header-title tabular");
    this.panelTitle.textContent = "Disconnected";
    this.panelSub = el("span", "hud-header-sub mono");
    hdrText.append(this.panelTitle, this.panelSub);
    hdrStatus.append(this.panelDot, hdrText);

    const collapseBtn = el("button", "btn btn-compact");
    collapseBtn.type = "button";
    collapseBtn.setAttribute("aria-label", "Collapse controls");
    collapseBtn.append(createChevronSvg(true));
    collapseBtn.addEventListener("click", () => this.setExpanded(false));
    hudHeader.append(hdrStatus, collapseBtn);

    // Primary Actions Section
    const actionsSection = el("div", "hud-section");
    const actionRow = el("div", "hud-row");
    this.connectBtn = makeBtn("Connect", "btn btn-primary btn-grow", () => {
      this.callbacks.onConnectToggle();
    });
    this.reconnectBtn = makeBtn("Reconnect", "btn btn-compact", () => {
      this.callbacks.onReconnect();
    });
    this.idrBtn = makeBtn("IDR", "btn btn-compact", () => {
      this.callbacks.onForceIdr();
    });
    const pairBtn = makeBtn("Pair", "btn btn-compact", () => {
      this.openPairingModal();
    });
    actionRow.append(this.connectBtn, this.reconnectBtn, this.idrBtn, pairBtn);
    actionsSection.append(actionRow);

    // Settings Section (Audio, Resolution/FPS, Theme)
    const settingsSection = el("div", "hud-section");

    const audioRow = el("div", "hud-setting-row");
    const audioLabel = el("span", "hud-setting-label");
    audioLabel.textContent = "Audio";
    const audioSeg = el("div", "segmented");
    audioSeg.setAttribute("role", "group");
    audioSeg.setAttribute("aria-label", "Audio mode");
    for (const [mode, label] of [
      ["hfp", "HFP"],
      ["web", "Web"],
      ["bt", "BT"]
    ] as const) {
      const btn = makeSegBtn(label, () => this.callbacks.onAudioModeChange(mode));
      this.audioModeBtns.set(mode, btn);
      audioSeg.append(btn);
    }
    audioRow.append(audioLabel, audioSeg);

    const videoRow = el("div", "hud-setting-row");
    const videoLabel = el("span", "hud-setting-label");
    videoLabel.textContent = "Video";
    const videoSeg = el("div", "segmented");
    videoSeg.setAttribute("role", "group");
    videoSeg.setAttribute("aria-label", "Video resolution and FPS");
    for (const [preset, label] of [
      ["1080p60", "1080p60"],
      ["720p60", "720p60"]
    ] as const) {
      const btn = makeSegBtn(label, () => this.callbacks.onVideoPresetChange(preset));
      this.videoPresetBtns.set(preset, btn);
      videoSeg.append(btn);
    }
    videoRow.append(videoLabel, videoSeg);

    const themeRow = el("div", "hud-setting-row");
    const themeLabel = el("span", "hud-setting-label");
    themeLabel.textContent = "Display";
    const themeSeg = el("div", "segmented");
    themeSeg.setAttribute("role", "group");
    themeSeg.setAttribute("aria-label", "Day or Night theme");
    for (const [theme, label] of [
      ["dark", "Night"],
      ["light", "Day"]
    ] as const) {
      const btn = makeSegBtn(label, () => this.callbacks.onThemeChange(theme));
      this.themeBtns.set(theme, btn);
      themeSeg.append(btn);
    }
    themeRow.append(themeLabel, themeSeg);

    settingsSection.append(audioRow, videoRow, themeRow);

    // Overlays & Mark Section
    const overlaySection = el("div", "hud-section");
    const overlayRow = el("div", "hud-row");
    this.telemetryBtn = makeBtn("Telemetry", "btn btn-grow", () => {
      this.callbacks.onTelemetryToggle(!this.settings.telemetryVisible);
    });
    this.touchDotsBtn = makeBtn("Touch Dots", "btn btn-grow", () => {
      this.callbacks.onTouchDotsToggle(!this.settings.touchDotsVisible);
    });
    this.markBtn = makeBtn("Mark", "btn btn-compact tabular", () => {
      const entry = this.callbacks.onMark();
      this.markBtn.textContent = `Mark #${entry.id}`;
    });
    overlayRow.append(this.telemetryBtn, this.touchDotsBtn, this.markBtn);
    overlaySection.append(overlayRow);

    // Phase 0 Smoke Test Section
    const smokeSection = el("div", "hud-section");
    const smokeHeading = el("div", "hud-section-label");
    smokeHeading.textContent = "Phase 0 Smoke Tests";
    const smokeGrid = el("div", "hud-grid-2");

    const webAudioTestBtn = makeBtn("WebAudio Test", "btn", () => {
      this.setSmokeStatus("Sent: webaudio_test");
      this.callbacks.onSmokeCommand("webaudio_test");
    });
    const hfpTestBtn = makeBtn("HFP SCO Test", "btn", () => {
      this.setSmokeStatus("Sent: hfp_test");
      this.callbacks.onSmokeCommand("hfp_test");
    });
    const micScoBtn = makeBtn("Mic (SCO)", "btn", () => {
      this.setSmokeStatus("Sent: mic_sco_test");
      this.callbacks.onSmokeCommand("mic_sco_test");
    });
    const micPhoneBtn = makeBtn("Mic (Phone)", "btn", () => {
      this.setSmokeStatus("Sent: mic_phone_test");
      this.callbacks.onSmokeCommand("mic_phone_test");
    });
    this.smokeButtons.push(webAudioTestBtn, hfpTestBtn, micScoBtn, micPhoneBtn);
    smokeGrid.append(webAudioTestBtn, hfpTestBtn, micScoBtn, micPhoneBtn);

    const downloadBtn = makeBtn("Download JSON Smoke Report", "btn", () => {
      this.callbacks.onDownloadReport();
    });

    this.smokeReadout = el("div", "smoke-readout mono");
    this.smokeReadout.textContent = "No smoke events yet";

    smokeSection.append(smokeHeading, smokeGrid, downloadBtn, this.smokeReadout);

    this.hudPanel.append(
      hudHeader,
      actionsSection,
      settingsSection,
      overlaySection,
      smokeSection
    );

    hudRoot.append(this.hudPill, this.hudPanel);

    // 5. Pairing Code & Host Modal
    this.modalBackdrop = el("div", "modal-backdrop");
    this.modalBackdrop.hidden = true;
    this.modalBackdrop.setAttribute("role", "dialog");
    this.modalBackdrop.setAttribute("aria-modal", "true");
    this.modalBackdrop.setAttribute("aria-labelledby", "pairing-modal-title");

    this.modalForm = el("form", "modal-dialog");
    this.modalForm.noValidate = true;

    const modalHeader = el("div", "modal-header");
    const modalTitle = el("h2", "modal-title");
    modalTitle.id = "pairing-modal-title";
    modalTitle.textContent = "Pair with Pixel";
    modalHeader.append(modalTitle);

    const modalDesc = el("p", "modal-desc");
    modalDesc.textContent =
      "Enter the 8-character pairing code shown in the tesmaps Android app. Saved offline on this browser.";

    // Pairing code input
    const codeField = el("div", "field");
    const codeLabel = el("label", "field-label");
    codeLabel.htmlFor = "tesmaps-pairing-code";
    codeLabel.textContent = "Pairing Code";
    this.codeInput = el("input", "field-input mono");
    this.codeInput.id = "tesmaps-pairing-code";
    this.codeInput.name = "code";
    this.codeInput.type = "text";
    this.codeInput.autocomplete = "off";
    this.codeInput.spellcheck = false;
    this.codeInput.placeholder = "TESMAPS1";
    this.codeInput.maxLength = 32;
    this.codeInput.addEventListener("input", () => this.updateCertPreview());
    codeField.append(codeLabel, this.codeInput);

    // Host IP + Port row
    const hostPortRow = el("div", "field-row");

    const hostField = el("div", "field");
    const hostLabel = el("label", "field-label");
    hostLabel.htmlFor = "tesmaps-host-ip";
    hostLabel.textContent = "Host IP (VPN)";
    this.hostInput = el("input", "field-input mono");
    this.hostInput.id = "tesmaps-host-ip";
    this.hostInput.name = "host";
    this.hostInput.type = "text";
    this.hostInput.inputMode = "decimal";
    this.hostInput.autocomplete = "off";
    this.hostInput.spellcheck = false;
    this.hostInput.addEventListener("input", () => {
      this.syncHostChips();
      this.updateCertPreview();
    });
    hostField.append(hostLabel, this.hostInput);

    const portField = el("div", "field");
    const portLabel = el("label", "field-label");
    portLabel.htmlFor = "tesmaps-host-port";
    portLabel.textContent = "Port";
    this.portInput = el("input", "field-input mono");
    this.portInput.id = "tesmaps-host-port";
    this.portInput.name = "port";
    this.portInput.type = "text";
    this.portInput.inputMode = "numeric";
    this.portInput.autocomplete = "off";
    portField.append(portLabel, this.portInput);

    hostPortRow.append(hostField, portField);

    // Host preset chips
    const presetRow = el("div", "preset-row");
    for (const presetIp of HOST_PRESETS) {
      const chip = el("button", "preset-chip mono");
      chip.type = "button";
      chip.textContent = presetIp;
      chip.dataset.ip = presetIp;
      chip.addEventListener("click", () => {
        this.hostInput.value = presetIp;
        this.syncHostChips();
        this.updateCertPreview();
      });
      this.hostChipBtns.push(chip);
      presetRow.append(chip);
    }

    // Live deterministic cert hash preview
    const certPreview = el("div", "cert-preview mono");
    this.certPreviewEpoch = el("span");
    this.certPreviewHash = el("span", "cert-preview-hash");
    certPreview.append(this.certPreviewEpoch, this.certPreviewHash);

    this.modalError = el("div", "field-error");
    this.modalError.setAttribute("role", "alert");

    const modalActions = el("div", "modal-actions");
    this.modalCancelBtn = makeBtn("Cancel", "btn", () => this.closePairingModal());
    const modalSaveBtn = el("button", "btn btn-primary");
    modalSaveBtn.type = "submit";
    modalSaveBtn.textContent = "Save & Connect";
    modalActions.append(this.modalCancelBtn, modalSaveBtn);

    this.modalForm.append(
      modalHeader,
      modalDesc,
      codeField,
      hostPortRow,
      presetRow,
      certPreview,
      this.modalError,
      modalActions
    );

    this.modalForm.addEventListener("submit", (ev) => {
      ev.preventDefault();
      this.handleModalSubmit();
    });

    this.modalBackdrop.addEventListener("keydown", (ev) => {
      if (ev.key === "Escape") {
        this.closePairingModal();
      }
    });

    this.modalBackdrop.append(this.modalForm);

    mountRoot.append(
      this.standbyStage,
      this.telemetryEl,
      this.audioUnlockBanner,
      hudRoot,
      this.modalBackdrop
    );

    this.applySettings(this.settings);
    this.updateStandbyTarget();
  }

  private addTelemetryRow(parent: HTMLElement, label: string): HTMLSpanElement {
    const row = el("div", "telemetry-row");
    const k = el("span", "telemetry-key");
    k.textContent = label;
    const v = el("span", "telemetry-val");
    v.textContent = "-";
    row.append(k, v);
    parent.append(row);
    return v;
  }

  applySettings(next: ClientSettings): void {
    const themeChanged =
      document.documentElement.dataset.theme !== next.theme;
    this.settings = { ...next };

    if (themeChanged) {
      document.documentElement.classList.add("no-transitions");
      document.documentElement.dataset.theme = next.theme;
      // Flush style recalc before restoring transitions on next frame
      void document.documentElement.offsetHeight;
      window.requestAnimationFrame(() => {
        document.documentElement.classList.remove("no-transitions");
      });
    }

    for (const [mode, btn] of this.audioModeBtns) {
      btn.setAttribute("aria-pressed", String(mode === next.audioMode));
    }
    for (const [preset, btn] of this.videoPresetBtns) {
      btn.setAttribute("aria-pressed", String(preset === next.videoPreset));
    }
    for (const [theme, btn] of this.themeBtns) {
      btn.setAttribute("aria-pressed", String(theme === next.theme));
    }

    this.telemetryEl.hidden = !next.telemetryVisible;
    this.telemetryBtn.classList.toggle("btn-active", next.telemetryVisible);
    this.telemetryBtn.setAttribute("aria-pressed", String(next.telemetryVisible));

    this.touchDotsBtn.classList.toggle("btn-active", next.touchDotsVisible);
    this.touchDotsBtn.setAttribute("aria-pressed", String(next.touchDotsVisible));

    this.updateStandbyTarget();
  }

  setExpanded(expanded: boolean): void {
    this.expanded = expanded;
    this.hudPill.hidden = expanded;
    this.hudPill.setAttribute("aria-expanded", String(expanded));
    this.hudPanel.hidden = !expanded;
    if (expanded) {
      this.bumpIdleTimer();
    } else {
      this.clearCollapseTimer();
    }
  }

  collapseIfOpen(): void {
    if (this.expanded && !this.modalOpen) {
      this.setExpanded(false);
    }
  }

  openPairingModal(): void {
    this.modalOpen = true;
    this.clearCollapseTimer();
    this.codeInput.value = this.settings.secret;
    this.hostInput.value = this.settings.host;
    this.portInput.value = String(this.settings.port);
    this.modalError.textContent = "";
    this.modalCancelBtn.hidden = this.settings.secret.length === 0 && !this.isConnected;
    this.syncHostChips();
    this.updateCertPreview();
    this.modalBackdrop.hidden = false;
  }

  closePairingModal(): void {
    this.modalOpen = false;
    this.modalBackdrop.hidden = true;
    if (this.expanded) {
      this.bumpIdleTimer();
    }
  }

  setSmokeStatus(text: string): void {
    this.smokeReadout.textContent = text;
    this.telSmokeVal.textContent = text;
  }

  recordSmokeEventDisplay(rec: SmokeEventRecord): void {
    const p = rec.payload;
    const parts: string[] = [];
    if (p.cmd) parts.push(p.cmd);
    else if (p.event) parts.push(p.event);
    if (p.status) parts.push(p.status);
    if (typeof p.scoSetupMs === "number") parts.push(`SCO ${p.scoSetupMs}ms`);
    if (typeof p.micStartupMs === "number") parts.push(`mic ${p.micStartupMs}ms`);
    if (typeof p.rmsDb === "number") parts.push(`${p.rmsDb.toFixed(1)} dBFS`);
    if (p.error) parts.push(`ERR: ${p.error}`);
    else if (p.detail) parts.push(p.detail);
    this.setSmokeStatus(parts.join(" · ") || JSON.stringify(p));
  }

  updateLiveState(params: {
    transport: TransportStatusInfo;
    video: VideoStatsSnapshot;
    audio: AudioStatsSnapshot;
    markCount: number;
    lastMark: MarkEntry | null;
  }): void {
    const { transport, video, audio, markCount, lastMark } = params;
    const connected = transport.state === "connected";
    const wasConnected = this.isConnected;
    this.isConnected = connected;

    if (connected && !wasConnected && this.expanded && !this.modalOpen) {
      this.bumpIdleTimer();
    }

    // Status dots
    this.standbyDot.dataset.state = transport.state;
    this.updateStandbyTarget(transport.mode);
    this.pillDot.dataset.state = transport.state;
    this.panelDot.dataset.state = transport.state;

    // Standby visibility: hide once active video frames are rendering
    this.standbyStage.hidden = video.hasActiveFrame;
    this.standbyDetail.textContent = video.lastError
      ? `${transport.detail} · ${video.lastError}`
      : transport.detail;
    this.standbyConnectBtn.textContent = connected ? "Disconnect" : "Connect";

    // Pill label
    if (connected) {
      this.pillLabel.textContent =
        video.renderFps > 0 ? `${Math.round(video.renderFps)} fps` : "Live";
    } else if (transport.state === "connecting" || transport.state === "reconnecting") {
      this.pillLabel.textContent = "Linking";
    } else {
      this.pillLabel.textContent = "Offline";
    }

    // Panel header & button states
    this.panelTitle.textContent =
      connected
        ? `Connected${transport.rttMs !== null ? ` · ${transport.rttMs.toFixed(1)} ms` : ""}`
        : transport.state === "reconnecting"
          ? `Reconnecting (#${transport.reconnectAttempt})`
          : transport.state === "connecting"
            ? "Connecting..."
            : transport.state === "error"
              ? "Connection Error"
              : "Disconnected";
    this.panelSub.textContent = `${this.settings.host}:${this.settings.port}`;

    this.connectBtn.textContent = connected ? "Disconnect" : "Connect";
    this.connectBtn.classList.toggle("btn-primary", !connected);
    this.idrBtn.disabled = !connected;
    for (const b of this.smokeButtons) {
      b.disabled = !connected;
    }

    // Audio unlock prompt
    this.audioUnlockBanner.hidden = !audio.needsUserGesture;

    // Telemetry overlay rows
    const rttStr = transport.rttMs !== null ? `${transport.rttMs.toFixed(1)}ms` : "-";
    this.telLinkVal.textContent = `${transport.mode === "ws" ? "tcp" : "udp"} · ${transport.state} · ${rttStr}`;

    const dimStr = video.width > 0 ? `${video.width}x${video.height}` : "-";
    this.telVideoVal.textContent = `${dimStr} · ${video.rxFps}/${video.renderFps}fps · q:${video.decodeQueueSize} · drop:${video.droppedFrames} · ${video.renderer}`;

    const bufMs = Math.max(audio.mediaBufferedMs, audio.speechBufferedMs);
    this.telAudioVal.textContent = `${this.settings.audioMode} · ${audio.contextState} · ${bufMs}ms · ur:${audio.underruns}${audio.ducking ? " · duck" : ""}`;

    this.telCertVal.textContent =
      transport.epoch !== null && transport.certHashHex
        ? `ep:${transport.epoch} · ${transport.certHashHex.slice(0, 12)}`
        : transport.mode === "ws"
          ? "page TLS"
          : "unpaired";

    this.telMarksVal.textContent =
      lastMark ? `${markCount} (last #${lastMark.id})` : "0";
  }

  private updateStandbyTarget(mode: TransportMode = "wt"): void {
    const codeHint = this.settings.secret ? `code ${this.settings.secret}` : "unpaired";
    const endpoint = mode === "ws" ? webSocketUrl(location) : `https://${this.settings.host}:${this.settings.port}/wt`;
    this.standbyTarget.textContent = `${endpoint} · ${codeHint}`;
  }

  private syncHostChips(): void {
    const cur = this.hostInput.value.trim();
    for (const chip of this.hostChipBtns) {
      chip.setAttribute("aria-pressed", String(chip.dataset.ip === cur));
    }
  }

  private updateCertPreview(): void {
    const norm = normalizeSecret(this.codeInput.value);
    const host = this.hostInput.value.trim();
    if (!norm) {
      this.certPreviewEpoch.textContent = "Cert SHA-256 preview";
      this.certPreviewHash.textContent = "Enter pairing code to compute hash";
      return;
    }
    if (!isValidIpv4(host)) {
      this.certPreviewEpoch.textContent = "Cert SHA-256 preview";
      this.certPreviewHash.textContent = "Enter a valid IPv4 host (e.g. 169.254.77.1)";
      return;
    }
    try {
      const bundle = buildWebTransportCertHashes(norm, host);
      this.certPreviewEpoch.textContent = `13-day Epoch ${bundle.epoch} · SHA-256`;
      this.certPreviewHash.textContent = bundle.current.sha256Hex.slice(0, 32) + "...";
    } catch {
      this.certPreviewEpoch.textContent = "Cert SHA-256 preview";
      this.certPreviewHash.textContent = "Unable to derive certificate";
    }
  }

  private handleModalSubmit(): void {
    const norm = normalizeSecret(this.codeInput.value);
    const host = this.hostInput.value.trim();
    const port = Number(this.portInput.value.trim());

    if (!norm) {
      this.modalError.textContent = "Pairing code must contain at least one letter or digit.";
      return;
    }
    if (!isValidIpv4(host)) {
      this.modalError.textContent = "Host must be a valid IPv4 address (e.g. 169.254.77.1).";
      return;
    }
    if (!isValidPort(port)) {
      this.modalError.textContent = "Port must be an integer between 1 and 65535.";
      return;
    }

    this.modalError.textContent = "";
    this.closePairingModal();
    this.callbacks.onSavePairing({ secret: norm, host, port });
  }

  private bumpIdleTimer(): void {
    this.clearCollapseTimer();
    if (!this.expanded || this.modalOpen || !this.isConnected) return;
    this.collapseTimer = window.setTimeout(() => {
      this.collapseTimer = null;
      if (this.expanded && !this.modalOpen && this.isConnected) {
        this.setExpanded(false);
      }
    }, AUTO_COLLAPSE_MS);
  }

  private clearCollapseTimer(): void {
    if (this.collapseTimer !== null) {
      window.clearTimeout(this.collapseTimer);
      this.collapseTimer = null;
    }
  }
}

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className?: string
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  return node;
}

function makeBtn(label: string, className: string, onClick: () => void): HTMLButtonElement {
  const btn = el("button", className);
  btn.type = "button";
  btn.textContent = label;
  btn.addEventListener("click", onClick);
  return btn;
}

function makeSegBtn(label: string, onClick: () => void): HTMLButtonElement {
  const btn = el("button", "seg-btn");
  btn.type = "button";
  btn.textContent = label;
  btn.addEventListener("click", onClick);
  return btn;
}

function createChevronSvg(up: boolean): SVGSVGElement {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("width", "16");
  svg.setAttribute("height", "16");
  svg.setAttribute("viewBox", "0 0 16 16");
  svg.setAttribute("fill", "none");
  svg.setAttribute("aria-hidden", "true");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", up ? "M4 10L8 6L12 10" : "M4 6L8 10L12 6");
  path.setAttribute("stroke", "currentColor");
  path.setAttribute("stroke-width", "1.6");
  path.setAttribute("stroke-linecap", "round");
  path.setAttribute("stroke-linejoin", "round");
  svg.append(path);
  return svg;
}
