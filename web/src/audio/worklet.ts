import type { AudioMode, AudioPacket } from "../protocol/wire.ts";

export interface AudioStatsSnapshot {
  readonly supported: boolean;
  readonly contextState: string;
  readonly sampleRate: number;
  readonly mediaBufferedMs: number;
  readonly speechBufferedMs: number;
  readonly underruns: number;
  readonly ducking: boolean;
  readonly packetsReceived: number;
  readonly enabled: boolean;
  readonly needsUserGesture: boolean;
}

export interface AudioPipelineCallbacks {
  onStateChange?: (stats: AudioStatsSnapshot) => void;
}

interface WorkletStatsMsg {
  type: "stats";
  mediaBufferedMs: number;
  speechBufferedMs: number;
  underruns: number;
  ducking: boolean;
  mediaActive: boolean;
  speechActive: boolean;
}

export function isAudioWorkletSupported(): boolean {
  return (
    typeof globalThis.AudioContext === "function" &&
    typeof globalThis.AudioWorkletNode === "function"
  );
}

export class AudioPipeline {
  private readonly callbacks: AudioPipelineCallbacks;
  private ctx: AudioContext | null = null;
  private workletNode: AudioWorkletNode | null = null;
  private gainNode: GainNode | null = null;
  private initPromise: Promise<boolean> | null = null;
  private readonly pendingPackets: AudioPacket[] = [];
  private mode: AudioMode = "hfp";
  private forceAudible = false;

  private mediaBufferedMs = 0;
  private speechBufferedMs = 0;
  private underruns = 0;
  private ducking = false;
  private packetsReceived = 0;

  private readonly onUserGesture = () => {
    void this.unlock();
  };

  private readonly onVisibilityChange = () => {
    if (document.visibilityState === "visible" && this.shouldBeAudible()) {
      void this.tryResume();
    }
  };

  constructor(callbacks: AudioPipelineCallbacks = {}) {
    this.callbacks = callbacks;
    window.addEventListener("pointerdown", this.onUserGesture, { passive: true });
    window.addEventListener("keydown", this.onUserGesture, { passive: true });
    document.addEventListener("visibilitychange", this.onVisibilityChange);
  }

  setMode(mode: AudioMode): void {
    this.mode = mode;
    if (mode !== "web") {
      this.forceAudible = false;
    }
    this.applyGain();
    if (this.shouldBeAudible()) {
      void this.unlock();
    }
    this.emitState();
  }

  /** Ensure WebAudio output is active (e.g., when running Phase 0 Test 3a WebAudio test). */
  async prepareForWebAudioTest(): Promise<boolean> {
    this.forceAudible = true;
    const ready = await this.unlock();
    this.applyGain();
    this.emitState();
    return ready;
  }

  private shouldBeAudible(): boolean {
    return this.mode === "web" || this.forceAudible;
  }

  async unlock(): Promise<boolean> {
    const initialized = await this.ensureInitialized();
    if (!initialized || !this.ctx) return false;
    await this.tryResume();
    this.applyGain();
    this.emitState();
    return this.ctx.state === "running";
  }

  private async ensureInitialized(): Promise<boolean> {
    if (this.workletNode && this.ctx && this.ctx.state !== "closed") {
      return true;
    }
    if (!isAudioWorkletSupported()) {
      return false;
    }
    if (this.initPromise) {
      return this.initPromise;
    }

    this.initPromise = (async () => {
      try {
        let ctx: AudioContext;
        try {
          ctx = new AudioContext({ sampleRate: 48_000, latencyHint: "interactive" });
        } catch {
          ctx = new AudioContext({ latencyHint: "interactive" });
        }

        const moduleUrl = new URL("./audio-worklet.js", document.baseURI).href;
        await ctx.audioWorklet.addModule(moduleUrl);

        const node = new AudioWorkletNode(ctx, "tesmaps-audio-processor", {
          numberOfInputs: 0,
          numberOfOutputs: 1,
          outputChannelCount: [2]
        });
        const gain = ctx.createGain();
        gain.gain.value = this.shouldBeAudible() ? 1.0 : 0.0;

        node.connect(gain);
        gain.connect(ctx.destination);

        node.port.onmessage = (ev: MessageEvent<WorkletStatsMsg>) => {
          const data = ev.data;
          if (data && data.type === "stats") {
            this.mediaBufferedMs = data.mediaBufferedMs;
            this.speechBufferedMs = data.speechBufferedMs;
            this.underruns = data.underruns;
            this.ducking = data.ducking;
          }
        };

        ctx.onstatechange = () => {
          this.emitState();
          // Automatic recovery if browser suspends/interrupts AudioContext while audible
          if (
            this.shouldBeAudible() &&
            document.visibilityState === "visible" &&
            ctx.state !== "running" &&
            ctx.state !== "closed"
          ) {
            void ctx.resume().catch(() => {});
          }
        };

        this.ctx = ctx;
        this.workletNode = node;
        this.gainNode = gain;
        this.flushPendingPackets();
        this.emitState();
        return true;
      } catch {
        this.initPromise = null;
        return false;
      }
    })();

    return this.initPromise;
  }

  private async tryResume(): Promise<void> {
    if (!this.ctx || this.ctx.state === "running" || this.ctx.state === "closed") {
      return;
    }
    try {
      await this.ctx.resume();
    } catch {
      // Waiting for a user gesture
    }
  }

  private applyGain(): void {
    if (!this.gainNode || !this.ctx) return;
    const target = this.shouldBeAudible() ? 1.0 : 0.0;
    this.gainNode.gain.setTargetAtTime(target, this.ctx.currentTime, 0.015);
  }

  /** Push decoded AudioPacket into the AudioWorklet via zero-copy Transferable ArrayBuffer. */
  enqueuePacket(pkt: AudioPacket): void {
    this.packetsReceived++;
    if (!this.shouldBeAudible()) {
      return;
    }
    if (!this.workletNode) {
      if (this.pendingPackets.length >= 32) {
        this.pendingPackets.shift();
      }
      this.pendingPackets.push(pkt);
      void this.ensureInitialized();
      return;
    }
    this.postPacket(pkt);
  }

  private postPacket(pkt: AudioPacket): void {
    if (!this.workletNode) return;
    const pcm = pkt.pcm;
    this.workletNode.port.postMessage(
      {
        type: "pcm",
        streamId: pkt.streamId,
        sampleRate: pkt.sampleRate,
        flags: pkt.flags,
        pcm
      },
      [pcm.buffer]
    );
  }

  private flushPendingPackets(): void {
    if (!this.workletNode || this.pendingPackets.length === 0) return;
    while (this.pendingPackets.length > 0) {
      const pkt = this.pendingPackets.shift()!;
      if (this.shouldBeAudible()) {
        this.postPacket(pkt);
      }
    }
  }

  resetBuffers(): void {
    this.pendingPackets.length = 0;
    this.workletNode?.port.postMessage({ type: "reset" });
    this.mediaBufferedMs = 0;
    this.speechBufferedMs = 0;
    this.ducking = false;
  }

  getStats(): AudioStatsSnapshot {
    const state = this.ctx ? this.ctx.state : "uninitialized";
    return {
      supported: isAudioWorkletSupported(),
      contextState: state,
      sampleRate: this.ctx?.sampleRate ?? 48_000,
      mediaBufferedMs: this.mediaBufferedMs,
      speechBufferedMs: this.speechBufferedMs,
      underruns: this.underruns,
      ducking: this.ducking,
      packetsReceived: this.packetsReceived,
      enabled: this.shouldBeAudible(),
      needsUserGesture:
        this.shouldBeAudible() &&
        this.packetsReceived > 0 &&
        state !== "running"
    };
  }

  private emitState(): void {
    this.callbacks.onStateChange?.(this.getStats());
  }

  destroy(): void {
    this.pendingPackets.length = 0;
    window.removeEventListener("pointerdown", this.onUserGesture);
    window.removeEventListener("keydown", this.onUserGesture);
    document.removeEventListener("visibilitychange", this.onVisibilityChange);
    if (this.workletNode) {
      this.workletNode.disconnect();
      this.workletNode = null;
    }
    if (this.gainNode) {
      this.gainNode.disconnect();
      this.gainNode = null;
    }
    if (this.ctx && this.ctx.state !== "closed") {
      void this.ctx.close().catch(() => {});
    }
    this.ctx = null;
  }
}
