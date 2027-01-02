import "./style.css";
import { AudioPipeline } from "./audio/worklet.ts";
import { TouchController } from "./input/touch.ts";
import { HeatOffer } from "./net/heat.ts";
import { loadSettings, saveSettings, withoutCode, type ClientSettings } from "./net/storage.ts";
import { isWebTransportSupported, TesmapsTransport } from "./net/transport.ts";
import { pageBuild, PageUpdate } from "./net/update.ts";
import {
  isVideoPreset,
  videoPresetDimensions,
  type AudioMode,
  type ConfigControlMessage,
  type ControlJsonMessage,
  type PhoneStatusMessage,
  type SmokeEventControlMessage,
  type ThemeMode,
  type VideoPreset
} from "./protocol/wire.ts";
import { TelemetryCollector } from "./telemetry/collector.ts";
import { CarPage } from "./ui/page.ts";
import { ViewportWatch } from "./ui/viewport.ts";
import { isWebCodecsSupported, VideoPipeline } from "./video/decoder.ts";

/** More than the service worker waits for the phone before it answers with its own copy. */
const PAGE_FETCH_TIMEOUT_MS = 4000;

function registerServiceWorker(): void {
  if (!("serviceWorker" in navigator) || !window.isSecureContext) return;
  window.addEventListener("load", () => {
    void navigator.serviceWorker
      .register("./sw.js", { scope: "./" })
      .catch(() => {
        // Offline shell caching is best-effort on non-HTTPS dev origins
      });
  });
}

function bootstrap(): void {
  registerServiceWorker();

  const appRoot = document.getElementById("app");
  const canvas = document.getElementById("video-canvas") as HTMLCanvasElement | null;
  const touchOverlay = document.getElementById("touch-overlay");
  if (!appRoot || !canvas || !touchOverlay) {
    throw new Error("Missing required #app, #video-canvas, or #touch-overlay DOM elements");
  }

  let storage: Storage | null = null;
  try {
    storage = window.localStorage;
  } catch {
    storage = null;
  }

  const loaded = loadSettings(storage, window.location.hash);
  let settings: ClientSettings = loaded.settings;
  if (loaded.fromFragment && settings.secret) keepCodeOutOfTheAddressBar();

  const telemetry = new TelemetryCollector();
  const heat = new HeatOffer();
  let page: CarPage | null = null;
  let transport: TesmapsTransport | null = null;

  const audio = new AudioPipeline({
    onStateChange: () => refreshPage()
  });

  let touch: TouchController | null = null;

  const video = new VideoPipeline(canvas, {
    onRequestIdr: (reason) => {
      transport?.sendJson({ type: "idr_request", reason, tsMs: Date.now() });
    },
    onFirstFrame: () => {
      video.invalidateDisplayRect();
      touch?.invalidateDisplayRect();
      refreshPage();
    },
    onVideoResize: () => {
      video.invalidateDisplayRect();
      touch?.invalidateDisplayRect();
    },
    onError: () => refreshPage()
  });

  const activeTouch = new TouchController({
    surface: canvas,
    overlay: touchOverlay,
    getDisplayRect: () => video.getVideoDisplayRect(),
    onSendTouch: (action, actionIndex, pointers, reliable) => {
      video.notifyTouch();
      transport?.sendTouch(action, actionIndex, pointers, reliable);
    },
    onUserActivity: () => {
      page?.closePanel();
    }
  });
  touch = activeTouch;
  activeTouch.setShowDots(settings.touchDotsVisible);

  const viewport = new ViewportWatch(
    canvas,
    () => document.activeElement instanceof HTMLInputElement,
    () => {
      if (activeTransport.isConnected()) {
        activeTransport.sendJson({ type: "config", videoPreset: settings.videoPreset, viewport: viewport.take() });
      }
    },
    () => window.devicePixelRatio || 1
  );
  new ResizeObserver(() => {
    video.invalidateDisplayRect();
    activeTouch.invalidateDisplayRect();
    viewport.onResize();
  }).observe(canvas);

  const ownBuild = pageBuild(document.head.innerHTML);
  const update = new PageUpdate({
    own: ownBuild,
    storage,
    fetchPage: async () => {
      const resp = await fetch(window.location.pathname + window.location.search, {
        cache: "no-store",
        signal: AbortSignal.timeout(PAGE_FETCH_TIMEOUT_MS)
      });
      return resp.text();
    },
    reload: () => window.location.reload()
  });

  const activeTransport = new TesmapsTransport({
    onPageBuild: (phoneBuild) => update.check(phoneBuild),
    onFlagsChange: (flags) => {
      video.setFlags(flags);
      activeTouch.setImmediateMove(flags.has("touch"));
    },
    onStatusChange: () => refreshPage(),
    onConnected: () => {
      const dims = videoPresetDimensions(settings.videoPreset);
      activeTransport.sendJson({
        type: "hello",
        version: 1,
        client: "tesmaps-web",
        pageBuild: ownBuild,
        userAgent: navigator.userAgent,
        width: dims.width,
        height: dims.height,
        dpr: window.devicePixelRatio || 1,
        audioMode: settings.audioMode,
        videoPreset: settings.videoPreset,
        nightMode: settings.theme === "dark",
        webCodecs: isWebCodecsSupported(),
        webTransport: isWebTransportSupported()
      });
      activeTransport.sendJson({
        type: "config",
        audioMode: settings.audioMode,
        videoPreset: settings.videoPreset,
        width: dims.width,
        height: dims.height,
        fps: dims.fps,
        nightMode: settings.theme === "dark",
        viewport: viewport.take()
      });
      activeTransport.sendJson({ type: "idr_request", reason: "session_start", tsMs: Date.now() });
      refreshPage();
    },
    onDisconnected: () => {
      video.reset();
      audio.resetBuffers();
      refreshPage();
    },
    onControlJson: (msg: ControlJsonMessage) => {
      if (msg.type === "smoke_event") {
        const smokeEvent = msg as SmokeEventControlMessage;
        if (
          (smokeEvent.cmd === "webaudio_test" || smokeEvent.event === "webaudio_test") &&
          smokeEvent.status === "started"
        ) {
          void audio.prepareForWebAudioTest();
        }
        const rec = telemetry.recordSmokeEvent(smokeEvent);
        page?.showTestResult(rec);
      } else if (msg.type === "phone_status") {
        if (heat.shouldOffer((msg as PhoneStatusMessage).thermal, settings.videoPreset)) {
          page?.offerLowerResolution();
          sendTelemetrySnapshot("heat_offer");
        }
      } else if (msg.type === "config") {
        // Chosen in the phone app (or stepped by ThermalGovernor). Without this, the next connection would bring the old choice back.
        const { videoPreset } = msg as ConfigControlMessage;
        if (isVideoPreset(videoPreset)) persistAndApply({ videoPreset });
      }
    },
    onVideoPacket: (pkt) => {
      video.enqueuePacket(pkt);
    },
    onAudioPacket: (pkt) => {
      audio.enqueuePacket(pkt);
    },
    onRttUpdate: () => refreshPage()
  });
  transport = activeTransport;

  function persistAndApply(patch: Partial<ClientSettings>): void {
    settings = { ...settings, ...patch };
    saveSettings(storage, settings);
    page?.applySettings(settings);
  }

  function keepCodeOutOfTheAddressBar(): void {
    // Without storage, the address is the only place that keeps the code over a reload.
    if (saveSettings(storage, settings)) {
      window.history.replaceState(null, "", window.location.pathname + window.location.search + withoutCode(window.location.hash));
    }
  }

  function connect(): void {
    activeTransport.connect({ secret: settings.secret, host: settings.host, port: settings.port });
  }

  // The browser starts sound only after a touch.
  function connectByHand(): void {
    void audio.unlock();
    connect();
  }

  function changeVideoPreset(preset: VideoPreset): void {
    persistAndApply({ videoPreset: preset });
    const dims = videoPresetDimensions(preset);
    activeTransport.sendJson({
      type: "smoke_cmd",
      cmd: "set_video",
      width: dims.width,
      height: dims.height,
      fps: dims.fps
    });
  }

  page = new CarPage(appRoot, canvas, settings, {
    onConnect: connectByHand,
    onDisconnect: () => activeTransport.disconnect("Disconnected by user"),
    onRefreshPicture: () => {
      activeTransport.sendJson({ type: "idr_request", reason: "manual_hud", tsMs: Date.now() });
    },
    onSavePairing: (next) => {
      persistAndApply(next);
      connectByHand();
    },
    onAudioModeChange: (mode: AudioMode) => {
      persistAndApply({ audioMode: mode });
      audio.setMode(mode);
      activeTransport.sendJson({ type: "config", audioMode: mode });
    },
    onVideoPresetChange: changeVideoPreset,
    onHeatAnswer: (use720p) => {
      sendTelemetrySnapshot(use720p ? "heat_use_720p" : "heat_keep_1080p");
      if (use720p) changeVideoPreset("720p60");
    },
    onThemeChange: (theme: ThemeMode) => {
      persistAndApply({ theme });
      activeTransport.sendJson({ type: "config", nightMode: theme === "dark" });
    },
    onTelemetryToggle: (visible: boolean) => {
      persistAndApply({ telemetryVisible: visible });
    },
    onTouchDotsToggle: (visible: boolean) => {
      persistAndApply({ touchDotsVisible: visible });
      activeTouch.setShowDots(visible);
    },
    onMark: () => {
      const entry = telemetry.addMark(
        `mark_${telemetry.getMarkCount() + 1}`,
        activeTransport.getStatus(),
        video.sampleStats()
      );
      sendTelemetrySnapshot(entry.label);
      refreshPage();
      return entry;
    },
    onTest: (cmd) => {
      if (cmd === "webaudio_test") {
        void audio.prepareForWebAudioTest().finally(() => {
          activeTransport.sendJson({ type: "smoke_cmd", cmd });
        });
        return;
      }
      activeTransport.sendJson({ type: "smoke_cmd", cmd });
    },
    onDownloadReport: () => {
      const report = telemetry.buildReport({
        transport: activeTransport.getStatus(),
        video: video.sampleStats(),
        audio: audio.getStats(),
        videoPreset: settings.videoPreset,
        audioMode: settings.audioMode,
        touchEventsSent: activeTouch.getEventsSent()
      });
      telemetry.downloadReport(report);
    },
    onUnlockAudio: () => {
      void audio.unlock();
    }
  });

  function refreshPage(): void {
    page?.update({ transport: activeTransport.getStatus(), video: video.sampleStats(), audio: audio.getStats() });
  }

  function sendTelemetrySnapshot(mark?: string): void {
    const tStatus = activeTransport.getStatus();
    const vStats = video.sampleStats();
    const aStats = audio.getStats();
    const sample = telemetry.recordSample(tStatus, vStats, aStats, settings.audioMode);
    if (activeTransport.isConnected()) {
      // The phone keeps this in its own log. No addresses and no touch positions in here.
      activeTransport.sendJson({
        type: "telemetry",
        tsMs: sample.tsMs,
        link: sample.link,
        leftUdp: tStatus.leftUdp,
        rttMs: sample.rttMs,
        heartbeatMs: activeTransport.heartbeatMs,
        rxFps: sample.rxFps,
        renderFps: sample.renderFps,
        rxTotal: vStats.totalRxFrames,
        drawnTotal: vStats.totalRenderedFrames,
        freezes: video.smoothness.freezes,
        arrivalGapMs: video.smoothness.takeGaps(),
        droppedFrames: sample.droppedFrames,
        drops: vStats.drops,
        bufferedFrames: vStats.bufferedFrames,
        bufferDelayMs: vStats.bufferDelayMs,
        touchSendMs: activeTouch.sendDelays.take(),
        decodeQueueSize: sample.decodeQueueSize,
        codec: vStats.codec,
        videoWidth: sample.videoWidth,
        videoHeight: sample.videoHeight,
        renderer: sample.renderer,
        audioMode: sample.audioMode,
        audioState: sample.audioState,
        audioBufferMs: sample.audioBufferMs,
        audioUnderruns: sample.audioUnderruns,
        visibilityState: sample.visibilityState,
        ...(mark ? { mark } : {})
      });
    }
  }

  // 1 Hz telemetry loop (records locally and reports to phone while connected)
  window.setInterval(() => {
    sendTelemetrySnapshot();
    refreshPage();
  }, 1000);

  // Resume cleanly on network/visibility changes
  window.addEventListener("online", () => activeTransport.nudgeReconnect());
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") {
      activeTransport.nudgeReconnect();
    }
  });

  // React to runtime hash edits (e.g., dev pasting #code=TESMAPS1&host=127.0.0.1)
  window.addEventListener("hashchange", () => {
    const updated = loadSettings(storage, window.location.hash);
    if (updated.fromFragment) {
      persistAndApply(updated.settings);
      keepCodeOutOfTheAddressBar();
      if (settings.secret) connect();
    }
  });

  // Apply initial audio mode after video/transport/hud are initialized, then start
  audio.setMode(settings.audioMode);
  refreshPage();
  if (settings.secret) connect();
}

bootstrap();
