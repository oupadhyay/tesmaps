import { buildWebTransportCertHashes, normalizeSecret } from "../crypto/cert.ts";
import type { AudioStatsSnapshot } from "../audio/worklet.ts";
import { HOST_PRESETS, isValidIpv4, isValidPort, type ClientSettings } from "../net/storage.ts";
import type { TransportStatusInfo } from "../net/transport.ts";
import type { AudioMode, SmokeCommandName, ThemeMode, VideoPreset } from "../protocol/wire.ts";
import type { MarkEntry, SmokeEventRecord } from "../telemetry/collector.ts";
import type { VideoStatsSnapshot } from "../video/decoder.ts";
import { signFor } from "./sign.ts";

export interface PageCallbacks {
  onConnect: () => void;
  onDisconnect: () => void;
  onRefreshPicture: () => void;
  onSavePairing: (next: { secret: string; host: string; port: number }) => void;
  onAudioModeChange: (mode: AudioMode) => void;
  onVideoPresetChange: (preset: VideoPreset) => void;
  /** The answer to [CarPage.offerLowerResolution]. */
  onHeatAnswer: (use720p: boolean) => void;
  onThemeChange: (theme: ThemeMode) => void;
  onTelemetryToggle: (visible: boolean) => void;
  onTouchDotsToggle: (visible: boolean) => void;
  onMark: () => MarkEntry;
  onTest: (cmd: Exclude<SmokeCommandName, "set_video">) => void;
  onDownloadReport: () => void;
  onUnlockAudio: () => void;
}

export interface LiveState {
  readonly transport: TransportStatusInfo;
  readonly video: VideoStatsSnapshot;
  readonly audio: AudioStatsSnapshot;
}

const TAB_VISIBLE_MS = 5000;
const PANEL_IDLE_MS = 20_000;
const HEAT_PROMPT_MS = 30_000;
/** A touch this close to the top edge brings the tab back. */
const TOP_EDGE_PX = 90;

/**
 * Everything on the page except the picture: the signs, and the controls that hang from the top edge of the screen.
 * While Android Auto is on the screen, nothing here moves and hidden parts are not updated.
 */
export class CarPage {
  private readonly callbacks: PageCallbacks;
  private settings: ClientSettings;
  private live: LiveState | null = null;
  private formOpen = false;

  private readonly sign = el("section", "sign");
  private readonly signTitle = el("h1", "sign-title");
  private readonly signText = el("p", "sign-text");
  private readonly signButton = button("Connect", () => this.callbacks.onConnect(), "btn btn-main");
  private readonly signTab = button("Advanced", () => this.onSignTab(), "sign-tab");

  private readonly form = el("form", "form");
  private readonly codeInput = input("code", "text");
  private readonly hostInput = input("host", "decimal");
  private readonly portInput = input("port", "numeric");
  private readonly formError = el("p", "form-error");
  private readonly advanced = el("div", "advanced");
  private readonly certificate = el("p", "note");
  private readonly cancelButton = button("Cancel", () => this.closeForm());
  private readonly hostButtons = new Map<string, HTMLButtonElement>();

  private readonly tab = button("Controls", () => this.openPanel(), "controls-tab");
  private readonly soundPrompt = button("Turn on sound", () => this.callbacks.onUnlockAudio(), "controls-tab");
  private readonly heatPrompt = el("div", "panel heat");
  private readonly panel = el("section", "panel");
  private readonly mainView = el("div", "view");
  private readonly detailsView = el("div", "view");
  private readonly panelTitle = el("h2", "panel-title");
  private readonly soundNote = el("p", "note");
  private readonly testResult = el("p", "note");
  private readonly telemetryButton: HTMLButtonElement;
  private readonly touchesButton: HTMLButtonElement;
  private readonly testButtons: HTMLButtonElement[] = [];
  private readonly choices: { button: HTMLButtonElement; chosen: (s: ClientSettings) => boolean }[] = [];

  private readonly numbers = el("dl", "numbers");
  private readonly numberValues = new Map<string, HTMLElement>();

  private tabTimer: number | undefined;
  private panelTimer: number | undefined;
  private heatTimer: number | undefined;

  constructor(root: HTMLElement, picture: HTMLElement, settings: ClientSettings, callbacks: PageCallbacks) {
    this.callbacks = callbacks;
    this.settings = settings;
    this.telemetryButton = button("Show numbers", () => callbacks.onTelemetryToggle(!this.settings.telemetryVisible));
    this.touchesButton = button("Show touches", () => callbacks.onTouchDotsToggle(!this.settings.touchDotsVisible));

    this.buildSign();
    this.buildPanel();
    this.numbers.hidden = true;
    for (const name of ["Connection", "Picture", "Lost", "Buffer", "Sound", "Certificate"]) {
      const value = el("dd");
      this.numbers.append(text("dt", name), value);
      this.numberValues.set(name, value);
    }

    this.tab.hidden = true;
    this.soundPrompt.hidden = true;
    const top = el("div", "top");
    top.append(this.tab, this.soundPrompt, this.heatPrompt, this.panel);
    root.append(this.numbers, top, this.sign);

    // The touch also goes to Android Auto, which has nothing there but the map.
    picture.addEventListener("pointerdown", (ev) => {
      if (ev.clientY < TOP_EDGE_PX) this.showTab();
    });
    window.addEventListener("keydown", () => this.showTab());
    this.applySettings(settings);
  }

  applySettings(settings: ClientSettings): void {
    this.settings = settings;
    for (const { button, chosen } of this.choices) button.setAttribute("aria-pressed", String(chosen(settings)));
    this.telemetryButton.setAttribute("aria-pressed", String(settings.telemetryVisible));
    this.touchesButton.setAttribute("aria-pressed", String(settings.touchDotsVisible));
    this.soundNote.textContent =
      settings.audioMode === "web"
        ? "Only the test sound plays in this browser. Android Auto\u2019s sound comes over Bluetooth."
        : "Android Auto\u2019s sound comes over the car\u2019s Bluetooth.";
    this.render();
  }

  update(live: LiveState): void {
    this.live = live;
    this.render();
  }

  closePanel(): void {
    window.clearTimeout(this.panelTimer);
    this.panel.hidden = true;
  }

  showTestResult(record: SmokeEventRecord): void {
    const { cmd, event, status, detail, error } = record.payload;
    this.testResult.textContent = error ?? detail ?? [cmd ?? event, status].filter(Boolean).join(": ");
  }

  offerLowerResolution(): void {
    this.heatPrompt.hidden = false;
    window.clearTimeout(this.heatTimer);
    this.heatTimer = window.setTimeout(() => (this.heatPrompt.hidden = true), HEAT_PROMPT_MS);
  }

  private render(): void {
    if (!this.live) return;
    const { transport, video, audio } = this.live;
    const sign = signFor({
      status: transport,
      hasCode: this.settings.secret !== "",
      hasPicture: video.hasActiveFrame,
      formOpen: this.formOpen,
      videoError: video.lastError
    });

    const wasLive = this.sign.hidden;
    this.sign.hidden = sign === null;
    if (sign) {
      if (wasLive) this.hideControls();
      this.sign.dataset.color = sign.color;
      setText(this.signTitle, sign.title);
      setText(this.signText, sign.text);
      this.signButton.hidden = sign.button === null;
      setText(this.signButton, sign.button ?? "");
      this.form.hidden = !sign.form;
      this.cancelButton.hidden = !this.formOpen || this.settings.secret === "";
      this.numbers.hidden = true;
      return;
    }

    if (!wasLive) this.showTab();
    this.soundPrompt.hidden = !audio.needsUserGesture || !this.panel.hidden;
    if (!this.soundPrompt.hidden) this.tab.hidden = true;
    this.numbers.hidden = !this.settings.telemetryVisible;
    if (!this.numbers.hidden) this.renderNumbers(this.live);
  }

  private renderNumbers({ transport, video, audio }: LiveState): void {
    const rtt = transport.rttMs === null ? "" : `, ${Math.round(transport.rttMs)} ms`;
    const lost = Object.entries(video.drops).filter(([, count]) => count > 0);
    const values: Record<string, string> = {
      Connection: `${transport.mode === "ws" ? "TCP" : "UDP"}${rtt}`,
      Picture: `${video.width}\u00d7${video.height}, ${Math.round(video.rxFps)} in, ${Math.round(video.renderFps)} drawn`,
      Lost: lost.map(([reason, count]) => `${reason.replaceAll("_", " ")} ${count}`).join(", ") || "none",
      Buffer: `${video.bufferedFrames} waiting, ${video.bufferDelayMs} ms`,
      Sound: this.settings.audioMode === "web" ? `browser, ${audio.contextState}` : "Bluetooth",
      Certificate: transport.certHashHex?.slice(0, 12) ?? "page"
    };
    for (const [name, value] of Object.entries(values)) setText(this.numberValues.get(name)!, value);
  }

  // --- Signs ---

  private buildSign(): void {
    const plate = el("div", "plate");
    const words = el("div", "words");
    words.append(this.signTitle, this.signText);
    const side = el("div", "side");

    this.codeInput.maxLength = 32;
    this.codeInput.className = "code";
    this.codeInput.setAttribute("autocapitalize", "characters");
    this.formError.setAttribute("role", "alert");

    const hosts = el("div", "row");
    for (const host of HOST_PRESETS) {
      const pick = button(host, () => {
        this.hostInput.value = host;
        this.renderAdvanced();
      });
      this.hostButtons.set(host, pick);
      hosts.append(pick);
    }
    const address = el("div", "row address");
    address.append(field("Host", this.hostInput), field("Port", this.portInput));
    this.advanced.append(address, hosts, this.certificate);
    this.advanced.hidden = true;

    const submit = button("Connect", () => {}, "btn btn-main");
    submit.type = "submit";
    const actions = el("div", "row");
    actions.append(submit, this.cancelButton);
    this.form.noValidate = true;
    this.form.append(field("Code", this.codeInput), this.formError, actions, this.advanced);
    this.form.addEventListener("submit", (ev) => {
      ev.preventDefault();
      this.submitForm();
    });
    this.form.addEventListener("input", () => this.renderAdvanced());

    side.append(this.form, this.signButton);
    plate.append(words, side);
    const head = el("header", "sign-head");
    head.append(text("span", "tesmaps"), this.signTab);
    this.sign.append(head, plate);
    this.resetForm();
  }

  /** Never shows the saved code. */
  private resetForm(): void {
    this.codeInput.value = "";
    this.hostInput.value = this.settings.host;
    this.portInput.value = String(this.settings.port);
    this.formError.textContent = "";
    this.renderAdvanced();
  }

  private onSignTab(): void {
    if (this.form.hidden) {
      this.formOpen = true;
      this.resetForm();
      this.advanced.hidden = false;
      this.render();
    } else {
      this.advanced.hidden = !this.advanced.hidden;
    }
    this.signTab.setAttribute("aria-expanded", String(!this.advanced.hidden));
  }

  private closeForm(): void {
    this.formOpen = false;
    this.advanced.hidden = true;
    this.signTab.setAttribute("aria-expanded", "false");
    this.render();
  }

  private openForm(): void {
    this.formOpen = true;
    this.resetForm();
    this.render();
  }

  private renderAdvanced(): void {
    const host = this.hostInput.value.trim();
    for (const [preset, pick] of this.hostButtons) pick.setAttribute("aria-pressed", String(preset === host));
    const code = normalizeSecret(this.codeInput.value) || this.settings.secret;
    let certificate = "depends on the code";
    if (code && isValidIpv4(host)) certificate = buildWebTransportCertHashes(code, host).current.sha256Hex.slice(0, 16);
    setText(this.certificate, `Certificate: ${certificate}`);
  }

  private submitForm(): void {
    // An empty field keeps the saved code, so that the host can change alone. A rejected code must be typed again.
    const rejected = this.live?.transport.problem === "rejected";
    const secret = normalizeSecret(this.codeInput.value) || (rejected ? "" : this.settings.secret);
    const host = this.hostInput.value.trim();
    const port = Number(this.portInput.value.trim());
    if (!secret) this.formError.textContent = "Type the code from the phone.";
    else if (!isValidIpv4(host)) this.formError.textContent = "The host must be an address such as 169.254.77.1.";
    else if (!isValidPort(port)) this.formError.textContent = "The port must be a number from 1 to 65535.";
    else {
      this.codeInput.blur(); // Closes the car's keyboard.
      this.callbacks.onSavePairing({ secret, host, port });
      this.resetForm();
      this.closeForm();
    }
  }

  // --- Controls ---

  private buildPanel(): void {
    this.panel.hidden = true;
    this.panel.setAttribute("aria-label", "Controls");
    this.panel.addEventListener("pointerdown", () => this.restartPanelTimer());

    const head = el("div", "panel-head");
    const back = button("Close", () => (this.detailsView.hidden ? this.closePanel() : this.showView("main")));
    head.append(this.panelTitle, back);

    this.mainView.append(
      this.choiceRow("Resolution", [
        ["1080p", (s) => s.videoPreset === "1080p60", () => this.callbacks.onVideoPresetChange("1080p60")],
        ["720p", (s) => s.videoPreset === "720p60", () => this.callbacks.onVideoPresetChange("720p60")],
        ["720p 30", (s) => s.videoPreset === "720p30", () => this.callbacks.onVideoPresetChange("720p30")]
      ]),
      this.choiceRow("Sound", [
        ["Car Bluetooth", (s) => s.audioMode !== "web", () => this.callbacks.onAudioModeChange("bt")],
        ["This browser", (s) => s.audioMode === "web", () => this.callbacks.onAudioModeChange("web")]
      ]),
      this.soundNote,
      this.choiceRow("Day/Night", [
        ["Day", (s) => s.theme === "light", () => this.callbacks.onThemeChange("light")],
        ["Night", (s) => s.theme === "dark", () => this.callbacks.onThemeChange("dark")]
      ]),
      row(
        button("Disconnect", () => this.callbacks.onDisconnect()),
        button("Details", () => this.showView("details"))
      ),
      text("p", "To open this again, touch the top edge of the screen.", "note")
    );

    const mark = button("Mark this moment", () => {
      mark.textContent = `Marked (${this.callbacks.onMark().id})`;
    });
    const test = (label: string, cmd: Exclude<SmokeCommandName, "set_video">) => {
      const start = button(label, () => {
        this.testResult.textContent = "Test started";
        this.callbacks.onTest(cmd);
      });
      this.testButtons.push(start);
      return start;
    };
    this.detailsView.append(
      row(button("Refresh picture", () => this.callbacks.onRefreshPicture()), button("Change code", () => this.openForm())),
      row(this.telemetryButton, this.touchesButton),
      row(mark, button("Save report", () => this.callbacks.onDownloadReport())),
      text("h3", "Tests"),
      row(test("Browser sound", "webaudio_test"), test("Bluetooth call sound", "hfp_test")),
      row(test("Car microphone", "mic_sco_test"), test("Phone microphone", "mic_phone_test")),
      this.testResult
    );
    this.testResult.textContent = "The result of a test shows here.";
    this.panel.append(head, this.mainView, this.detailsView);
    this.showView("main");

    const answer = (label: string, use720p: boolean) =>
      button(label, () => {
        this.heatPrompt.hidden = true;
        this.callbacks.onHeatAnswer(use720p);
      });
    this.heatPrompt.hidden = true;
    this.heatPrompt.append(
      text("p", "Your phone is getting warm. 720p is easier on it."),
      answer("Use 720p", true),
      answer("Keep 1080p", false)
    );
  }

  private choiceRow(
    label: string,
    options: [label: string, chosen: (s: ClientSettings) => boolean, choose: () => void][]
  ): HTMLElement {
    const group = el("div", options.length === 3 ? "choice choice-3" : "choice");
    group.setAttribute("role", "group");
    group.setAttribute("aria-label", label);
    group.append(text("span", label));
    for (const [name, chosen, choose] of options) {
      const option = button(name, choose);
      this.choices.push({ button: option, chosen });
      group.append(option);
    }
    return group;
  }

  private showView(view: "main" | "details"): void {
    this.mainView.hidden = view !== "main";
    this.detailsView.hidden = view !== "details";
    this.panelTitle.textContent = view === "main" ? "Controls" : "Details";
    this.panel.querySelector(".panel-head button")!.textContent = view === "main" ? "Close" : "Back";
  }

  private showTab(): void {
    if (!this.sign.hidden || !this.panel.hidden || !this.soundPrompt.hidden) return;
    this.tab.hidden = false;
    window.clearTimeout(this.tabTimer);
    this.tabTimer = window.setTimeout(() => (this.tab.hidden = true), TAB_VISIBLE_MS);
  }

  private openPanel(): void {
    this.tab.hidden = true;
    this.heatPrompt.hidden = true;
    this.showView("main");
    this.panel.hidden = false;
    this.restartPanelTimer();
  }

  private restartPanelTimer(): void {
    window.clearTimeout(this.panelTimer);
    this.panelTimer = window.setTimeout(() => this.closePanel(), PANEL_IDLE_MS);
  }

  private hideControls(): void {
    this.closePanel();
    this.tab.hidden = true;
    this.soundPrompt.hidden = true;
    this.heatPrompt.hidden = true;
  }
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className = ""): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  return node;
}

function text<K extends keyof HTMLElementTagNameMap>(tag: K, content: string, className = ""): HTMLElementTagNameMap[K] {
  const node = el(tag, className);
  node.textContent = content;
  return node;
}

/** Writing the same text again would still cost a layout. */
function setText(node: HTMLElement, content: string): void {
  if (node.textContent !== content) node.textContent = content;
}

function button(label: string, onClick: () => void, className = "btn"): HTMLButtonElement {
  const node = text("button", label, className);
  node.type = "button";
  node.addEventListener("click", onClick);
  return node;
}

function row(...children: HTMLElement[]): HTMLElement {
  const node = el("div", "row");
  node.append(...children);
  return node;
}

function input(name: string, mode: "text" | "decimal" | "numeric"): HTMLInputElement {
  const node = el("input");
  node.name = name;
  node.type = "text";
  node.inputMode = mode;
  node.autocomplete = "off";
  node.spellcheck = false;
  return node;
}

function field(label: string, control: HTMLInputElement): HTMLElement {
  const node = el("label", "field");
  node.append(text("span", label), control);
  return node;
}
