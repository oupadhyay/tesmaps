import type { AudioStatsSnapshot } from "../audio/worklet.ts";
import type { TransportStatusInfo } from "../net/transport.ts";
import type { AudioMode, SmokeEventControlMessage, VideoPreset } from "../protocol/wire.ts";
import type { VideoStatsSnapshot } from "../video/decoder.ts";

export interface TelemetrySample {
  readonly tsIso: string;
  readonly tsMs: number;
  readonly state: string;
  readonly link: string;
  readonly linkDetail: string;
  readonly rttMs: number | null;
  readonly rxFps: number;
  readonly renderFps: number;
  readonly decodeQueueSize: number;
  readonly droppedFrames: number;
  readonly videoWidth: number;
  readonly videoHeight: number;
  readonly renderer: string;
  readonly audioMode: AudioMode;
  readonly audioState: string;
  readonly audioBufferMs: number;
  readonly audioUnderruns: number;
  readonly ducking: boolean;
  readonly visibilityState: string;
}

export interface MarkEntry {
  readonly id: number;
  readonly tsIso: string;
  readonly tsMs: number;
  readonly label: string;
  readonly rttMs: number | null;
  readonly renderFps: number;
  readonly droppedFrames: number;
}

export interface SmokeEventRecord {
  readonly tsIso: string;
  readonly tsMs: number;
  readonly payload: SmokeEventControlMessage;
}

export interface SmokeReportPayload {
  readonly schema: "tesmaps-phase0-report-v1";
  readonly exportedAtIso: string;
  readonly environment: {
    readonly userAgent: string;
    readonly viewportCss: { width: number; height: number };
    readonly devicePixelRatio: number;
    readonly secureContext: boolean;
    readonly webTransportSupported: boolean;
    readonly webCodecsSupported: boolean;
    readonly audioWorkletSupported: boolean;
    readonly serviceWorkerControlled: boolean;
  };
  readonly target: {
    readonly url: string;
    readonly epoch: number | null;
    readonly certSha256Prefix: string | null;
    readonly videoPreset: VideoPreset;
    readonly audioMode: AudioMode;
  };
  readonly summary: {
    readonly sampleCount: number;
    readonly markCount: number;
    readonly smokeEventCount: number;
    readonly totalRxFrames: number;
    readonly totalRenderedFrames: number;
    readonly totalDroppedFrames: number;
    readonly touchEventsSent: number;
  };
  readonly marks: readonly MarkEntry[];
  readonly smokeEvents: readonly SmokeEventRecord[];
  readonly samples: readonly TelemetrySample[];
}

const MAX_SAMPLES = 1800; // 30 minutes at 1 Hz
const MAX_SMOKE_EVENTS = 200;

export class TelemetryCollector {
  private readonly samples: TelemetrySample[] = [];
  private readonly marks: MarkEntry[] = [];
  private readonly smokeEvents: SmokeEventRecord[] = [];
  private nextMarkId = 1;

  recordSample(
    transport: TransportStatusInfo,
    video: VideoStatsSnapshot,
    audio: AudioStatsSnapshot,
    audioMode: AudioMode
  ): TelemetrySample {
    const now = Date.now();
    const sample: TelemetrySample = {
      tsIso: new Date(now).toISOString(),
      tsMs: now,
      state: transport.state,
      link: transport.mode === "ws" ? "tcp" : "udp",
      linkDetail: transport.detail,
      rttMs: transport.rttMs,
      rxFps: video.rxFps,
      renderFps: video.renderFps,
      decodeQueueSize: video.decodeQueueSize,
      droppedFrames: video.droppedFrames,
      videoWidth: video.width,
      videoHeight: video.height,
      renderer: video.renderer,
      audioMode,
      audioState: audio.contextState,
      audioBufferMs: Math.max(audio.mediaBufferedMs, audio.speechBufferedMs),
      audioUnderruns: audio.underruns,
      ducking: audio.ducking,
      visibilityState: document.visibilityState
    };
    this.samples.push(sample);
    if (this.samples.length > MAX_SAMPLES) {
      this.samples.shift();
    }
    return sample;
  }

  addMark(
    label: string,
    transport: TransportStatusInfo,
    video: VideoStatsSnapshot
  ): MarkEntry {
    const now = Date.now();
    const entry: MarkEntry = {
      id: this.nextMarkId++,
      tsIso: new Date(now).toISOString(),
      tsMs: now,
      label,
      rttMs: transport.rttMs,
      renderFps: video.renderFps,
      droppedFrames: video.droppedFrames
    };
    this.marks.push(entry);
    return entry;
  }

  recordSmokeEvent(payload: SmokeEventControlMessage): SmokeEventRecord {
    const now = Date.now();
    const rec: SmokeEventRecord = {
      tsIso: new Date(now).toISOString(),
      tsMs: now,
      payload
    };
    this.smokeEvents.push(rec);
    if (this.smokeEvents.length > MAX_SMOKE_EVENTS) {
      this.smokeEvents.shift();
    }
    return rec;
  }

  getMarkCount(): number {
    return this.marks.length;
  }

  getLastMark(): MarkEntry | null {
    return this.marks.length > 0 ? this.marks[this.marks.length - 1]! : null;
  }

  getLastSmokeEvent(): SmokeEventRecord | null {
    return this.smokeEvents.length > 0
      ? this.smokeEvents[this.smokeEvents.length - 1]!
      : null;
  }

  buildReport(params: {
    transport: TransportStatusInfo;
    video: VideoStatsSnapshot;
    audio: AudioStatsSnapshot;
    videoPreset: VideoPreset;
    audioMode: AudioMode;
    touchEventsSent: number;
  }): SmokeReportPayload {
    return {
      schema: "tesmaps-phase0-report-v1",
      exportedAtIso: new Date().toISOString(),
      environment: {
        userAgent: navigator.userAgent,
        viewportCss: { width: window.innerWidth, height: window.innerHeight },
        devicePixelRatio: window.devicePixelRatio || 1,
        secureContext: window.isSecureContext,
        webTransportSupported: typeof globalThis.WebTransport === "function",
        webCodecsSupported: params.video.supported,
        audioWorkletSupported: params.audio.supported,
        serviceWorkerControlled: Boolean(navigator.serviceWorker?.controller)
      },
      target: {
        url: params.transport.url,
        epoch: params.transport.epoch,
        certSha256Prefix: params.transport.certHashHex
          ? params.transport.certHashHex.slice(0, 16)
          : null,
        videoPreset: params.videoPreset,
        audioMode: params.audioMode
      },
      summary: {
        sampleCount: this.samples.length,
        markCount: this.marks.length,
        smokeEventCount: this.smokeEvents.length,
        totalRxFrames: params.video.totalRxFrames,
        totalRenderedFrames: params.video.totalRenderedFrames,
        totalDroppedFrames: params.video.droppedFrames,
        touchEventsSent: params.touchEventsSent
      },
      marks: this.marks.slice(),
      smokeEvents: this.smokeEvents.slice(),
      samples: this.samples.slice()
    };
  }

  downloadReport(report: SmokeReportPayload): void {
    const json = JSON.stringify(report, null, 2);
    const blob = new Blob([json], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const stamp = report.exportedAtIso.replace(/[:.]/g, "-");
    const link = document.createElement("a");
    link.href = url;
    link.download = `tesmaps-phase0-report-${stamp}.json`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 5000);
  }
}
