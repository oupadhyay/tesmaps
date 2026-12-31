/** WebCodecs H.264 decode pipeline, adaptive burst drain, and cached-state WebGL2 / Canvas2D renderer. */

import type { PageFlag } from "../net/mode.ts";
import type { VideoPacket } from "../protocol/wire.ts";
import { FramePacer } from "./pacer.ts";
import { SmoothnessMeter } from "./smoothness.ts";

export type VideoRendererKind = "webgl2" | "canvas2d" | "none";

export interface VideoStatsSnapshot {
  readonly supported: boolean;
  readonly renderer: VideoRendererKind;
  readonly codec: string;
  readonly width: number;
  readonly height: number;
  readonly rxFps: number;
  readonly renderFps: number;
  readonly decodeQueueSize: number;
  readonly droppedFrames: number;
  readonly drops: Readonly<Record<DropReason, number>>;
  /** Frames that arrived but are not drawn yet. */
  readonly bufferedFrames: number;
  readonly bufferDelayMs: number;
  readonly totalRxFrames: number;
  readonly totalRenderedFrames: number;
  readonly waitingForKeyframe: boolean;
  readonly hasActiveFrame: boolean;
  readonly lastError: string | null;
}

export interface VideoDecoderCallbacks {
  onRequestIdr: (reason: string) => void;
  onFirstFrame?: (width: number, height: number) => void;
  onVideoResize?: (width: number, height: number) => void;
  onError?: (message: string) => void;
}

export interface DisplayRect {
  readonly left: number;
  readonly top: number;
  readonly width: number;
  readonly height: number;
}

const VERT_SHADER_SRC = `#version 300 es
precision highp float;
uniform vec2 uShown;
const vec2 POS[4] = vec2[4](
  vec2(-1.0, -1.0),
  vec2( 1.0, -1.0),
  vec2(-1.0,  1.0),
  vec2( 1.0,  1.0)
);
out vec2 vUv;
void main() {
  vec2 p = POS[gl_VertexID];
  vUv = 0.5 + vec2(p.x, -p.y) * 0.5 * uShown;
  gl_Position = vec4(p, 0.0, 1.0);
}
`;

const FRAG_SHADER_SRC = `#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
  fragColor = texture(uTex, vUv);
}
`;

const IDR_THROTTLE_MS = 500;

/**
 * Frames waiting for the decoder (1.5 s at 60 fps) before skipping to the next keyframe. The limit is high because
 * a keyframe costs a restart of Android Auto's video, about half a second without a picture.
 */
export const MAX_ENCODED_QUEUE = 90;

/** Decoded pictures come from a small pool in the video hardware, so the rest of a burst waits undecoded. */
const MAX_DECODED = 6;
/** Some decoders give out their first picture only after several frames. */
const MAX_IN_DECODER = 16;
/**
 * When a real Wi-Fi burst backs up undecoded frames, drop superseded decoded pictures from the pacer so the
 * hardware decoder keeps draining at full speed instead of filling MAX_ENCODED_QUEUE and triggering an IDR restart.
 */
const BURST_DRAIN_ENTER_ENCODED = 18;
/** A visible 60/30 Hz page completes rAF well within 100ms; longer means the tab is hidden/throttled. */
const DRAWING_ACTIVE_MS = 100;
/** The browser stops drawing hidden pages. Keep decoding, but hold only the newest picture. */
const NOT_DRAWING_MS = 500;
/** Initial ring-buffer capacity for encoded chunks (power of two >= MAX_ENCODED_QUEUE). */
const INITIAL_ENCODED_CAP = 128;

/** Why a received frame was never drawn. */
export type DropReason = "catch_up" | "hidden" | "backlog" | "waiting_for_keyframe" | "decoder";

export function isWebCodecsSupported(): boolean {
  return (
    typeof globalThis.VideoDecoder === "function" &&
    typeof globalThis.EncodedVideoChunk === "function"
  );
}

/** H.264 baseline 3.1, used when the stream does not say, or when the browser refuses what it says. */
export const FALLBACK_CODEC = "avc1.42E01F";

const HEX2: readonly string[] = Array.from({ length: 256 }, (_, i) =>
  i.toString(16).padStart(2, "0").toUpperCase()
);

/**
 * Builds the codec string from the first SPS in an Annex-B buffer, or returns null if it has none.
 * Uses 3-byte skip scanning and exits immediately at the first VCL slice NALU (types 1..5).
 */
export function codecFromSps(data: Uint8Array): string | null {
  const end = data.length - 6;
  for (let i = 0; i < end; ) {
    const b2 = data[i + 2]!;
    if (b2 > 1) {
      i += 3;
      continue;
    }
    if (b2 === 0) {
      i += data[i + 1] === 0 ? 1 : 2;
      continue;
    }
    if (data[i] === 0 && data[i + 1] === 0) {
      const naluType = data[i + 3]! & 0x1f;
      if (naluType === 7) {
        return `avc1.${HEX2[data[i + 4]!]!}${HEX2[data[i + 5]!]!}${HEX2[data[i + 6]!]!}`;
      }
      if (naluType >= 1 && naluType <= 5) {
        return null;
      }
    }
    i += 3;
  }
  return null;
}

export class VideoPipeline {
  private readonly canvas: HTMLCanvasElement;
  private readonly callbacks: VideoDecoderCallbacks;

  private decoder: VideoDecoder | null = null;
  private gl: WebGL2RenderingContext | null = null;
  private glProgram: WebGLProgram | null = null;
  private glVao: WebGLVertexArrayObject | null = null;
  private glTexture: WebGLTexture | null = null;
  private glShown: WebGLUniformLocation | null = null;
  private ctx2d: CanvasRenderingContext2D | null = null;
  private renderer: VideoRendererKind = "none";
  private contextLost = false;

  /** Cached WebGL2 viewport/uniform state to avoid redundant GL calls per frame. */
  private glStateValid = false;
  private lastGlCw = -1;
  private lastGlCh = -1;
  private lastGlShownW = -1;
  private lastGlShownH = -1;
  private lastGlFw = -1;
  private lastGlFh = -1;
  private lastGlFullCanvas = false;

  /** Cached CSS display rect invalidated on ResizeObserver / window.resize / video dimension change. */
  private cachedDisplayRect: DisplayRect | null = null;

  /** Ring buffer for undecoded EncodedVideoChunks (O(1) push/shift). */
  private encodedBuf: (EncodedVideoChunk | undefined)[] = new Array(INITIAL_ENCODED_CAP);
  private encodedHead = 0;
  private encodedCount = 0;
  private encodedMask = INITIAL_ENCODED_CAP - 1;

  /** Frames given to the decoder that have not come out yet. */
  private inDecoder = 0;
  private burstDrainEnabled = false;
  private burstDraining = false;
  private readonly pacer = new FramePacer<VideoFrame>();
  readonly smoothness = new SmoothnessMeter();
  private rafRequestedAt = 0;
  private rafId: number | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private windowResizeBound = false;

  private codec = FALLBACK_CODEC;
  /** The browser failed with this one before it gave out a picture. */
  private refusedCodec: string | null = null;
  private decodedAny = false;
  private waitingForKeyframe = true;
  private cachedSpsPps: Uint8Array | null = null;
  private lastIdrReqAt = Number.NEGATIVE_INFINITY;
  /** The part of the video that holds the picture, as the phone says with each frame. */
  private pictureWidth = 0;
  private pictureHeight = 0;
  private videoWidth = 0;
  private videoHeight = 0;
  private hasActiveFrame = false;
  private lastError: string | null = null;

  private totalRxFrames = 0;
  private totalRenderedFrames = 0;
  private readonly drops: Record<DropReason, number> = {
    catch_up: 0,
    hidden: 0,
    backlog: 0,
    waiting_for_keyframe: 0,
    decoder: 0
  };

  private rxWindowCount = 0;
  private renderWindowCount = 0;
  private rxFps = 0;
  private renderFps = 0;
  private lastFpsSampleAt = performance.now();

  private readonly onContextLost = (ev: Event) => {
    ev.preventDefault();
    this.contextLost = true;
    this.glStateValid = false;
  };

  private readonly onContextRestored = () => {
    this.contextLost = false;
    if (!this.initWebGL2Resources()) {
      this.glProgram = null;
      this.glVao = null;
      this.glTexture = null;
      this.glShown = null;
      this.invalidateGlGeometry();
    }
  };

  private readonly onWindowResize = () => {
    this.syncBackingStore();
  };

  private readonly onWindowScroll = () => {
    this.cachedDisplayRect = null;
  };

  constructor(canvas: HTMLCanvasElement, callbacks: VideoDecoderCallbacks) {
    this.canvas = canvas;
    this.callbacks = callbacks;
    this.initRenderer();
    this.syncBackingStore();

    if (typeof ResizeObserver !== "undefined") {
      this.resizeObserver = new ResizeObserver(() => this.syncBackingStore());
      this.resizeObserver.observe(this.canvas);
    }
    if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
      window.addEventListener("resize", this.onWindowResize, { passive: true });
      window.addEventListener("scroll", this.onWindowScroll, { passive: true });
      this.windowResizeBound = true;
    }
    this.canvas.addEventListener("webglcontextlost", this.onContextLost);
    this.canvas.addEventListener("webglcontextrestored", this.onContextRestored);
  }

  /** Applies behavioral video flags parsed from the phone's `transport.json`. */
  setFlags(flags: ReadonlySet<PageFlag>): void {
    this.pacer.setLowLatency(flags.has("pacer"));
    this.burstDrainEnabled = flags.has("burst_drain");
    if (!this.burstDrainEnabled) {
      this.burstDraining = false;
    }
  }

  /** Biases frame pacing toward minimum latency during active user touch interaction (`"pacer"` ON). */
  notifyTouch(now = performance.now()): void {
    this.pacer.notifyTouch(now);
  }

  /** Clears the cached CSS display rect (called automatically on resize / dimension changes). */
  invalidateDisplayRect(): void {
    this.cachedDisplayRect = null;
  }

  private initRenderer(): void {
    // No `desynchronized`: it can put a half-drawn frame on screen, which shows as flicker.
    const gl = this.canvas.getContext("webgl2", {
      alpha: false,
      antialias: false,
      depth: false,
      stencil: false,
      powerPreference: "high-performance",
      preserveDrawingBuffer: false
    });

    if (gl) {
      this.gl = gl;
      if (this.initWebGL2Resources()) {
        this.renderer = "webgl2";
        return;
      }
      this.gl = null;
    }

    const ctx2d = this.canvas.getContext("2d", {
      alpha: false
    });
    if (ctx2d) {
      this.ctx2d = ctx2d;
      this.renderer = "canvas2d";
      return;
    }

    this.renderer = "none";
  }

  private initWebGL2Resources(): boolean {
    const gl = this.gl;
    if (!gl) return false;

    const vs = compileShader(gl, gl.VERTEX_SHADER, VERT_SHADER_SRC);
    const fs = compileShader(gl, gl.FRAGMENT_SHADER, FRAG_SHADER_SRC);
    if (!vs || !fs) return false;

    const prog = gl.createProgram();
    if (!prog) return false;
    gl.attachShader(prog, vs);
    gl.attachShader(prog, fs);
    gl.linkProgram(prog);
    gl.deleteShader(vs);
    gl.deleteShader(fs);

    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      gl.deleteProgram(prog);
      return false;
    }

    const vao = gl.createVertexArray();
    const tex = gl.createTexture();
    if (!vao || !tex) {
      if (vao) gl.deleteVertexArray(vao);
      if (tex) gl.deleteTexture(tex);
      gl.deleteProgram(prog);
      return false;
    }

    // Bind invariant WebGL2 pipeline state once so per-frame draw only uploads & draws.
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    gl.clearColor(0, 0, 0, 1);
    gl.useProgram(prog);
    gl.bindVertexArray(vao);
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

    const loc = gl.getUniformLocation(prog, "uTex");
    if (loc) gl.uniform1i(loc, 0);

    this.glShown = gl.getUniformLocation(prog, "uShown");
    this.glProgram = prog;
    this.glVao = vao;
    this.glTexture = tex;
    this.invalidateGlGeometry();
    this.clearCanvas();
    return true;
  }

  private invalidateGlGeometry(): void {
    this.glStateValid = false;
    this.lastGlCw = -1;
    this.lastGlCh = -1;
    this.lastGlShownW = -1;
    this.lastGlShownH = -1;
    this.lastGlFw = -1;
    this.lastGlFh = -1;
    this.lastGlFullCanvas = false;
  }

  syncBackingStore(): void {
    this.cachedDisplayRect = null;
    const dpr = Math.max(1, window.devicePixelRatio || 1);
    const cssW = Math.max(1, this.canvas.clientWidth || window.innerWidth);
    const cssH = Math.max(1, this.canvas.clientHeight || window.innerHeight);
    const targetW = Math.round(cssW * dpr);
    const targetH = Math.round(cssH * dpr);
    if (this.canvas.width !== targetW || this.canvas.height !== targetH) {
      this.canvas.width = targetW;
      this.canvas.height = targetH;
      this.invalidateGlGeometry();
      if (!this.hasActiveFrame) {
        this.clearCanvas();
      }
    }
  }

  /** [wanted] is the stream's codec if this is a keyframe with an SPS. Only a keyframe can start a new decoder. */
  private ensureDecoder(wanted: string | null): boolean {
    if (!isWebCodecsSupported()) {
      this.lastError = "WebCodecs VideoDecoder unavailable (requires HTTPS SecureContext)";
      this.callbacks.onError?.(this.lastError);
      return false;
    }
    const codec = wanted === null || wanted === this.refusedCodec ? this.codec : wanted;
    if (this.decoder && this.decoder.state === "configured" && codec === this.codec) {
      return true;
    }

    this.closeDecoderOnly();
    this.dropEncoded();
    this.codec = codec;
    this.decodedAny = false;
    try {
      this.decoder = new VideoDecoder({
        output: (frame) => this.handleDecodedFrame(frame),
        error: (err) => {
          this.lastError = err instanceof Error ? err.message : String(err);
          if (!this.decodedAny && this.codec !== FALLBACK_CODEC) {
            this.refusedCodec = this.codec;
            this.codec = FALLBACK_CODEC;
          }
          this.waitingForKeyframe = true;
          this.dropEncoded();
          this.drops.decoder += this.inDecoder;
          this.inDecoder = 0;
          this.callbacks.onError?.(this.lastError);
          this.requestIdrThrottled("decoder_error");
        }
      });

      // Annex-B stream: omit `description` so Chromium accepts start-code NALUs directly.
      this.decoder.configure({
        codec: this.codec,
        hardwareAcceleration: "prefer-hardware",
        optimizeForLatency: true
      });
      this.waitingForKeyframe = true;
      this.lastError = null;
      return true;
    } catch (err) {
      if (codec !== FALLBACK_CODEC) {
        this.refusedCodec = codec;
        this.codec = FALLBACK_CODEC;
        return this.ensureDecoder(null);
      }
      this.lastError = err instanceof Error ? err.message : "VideoDecoder configure failed";
      this.callbacks.onError?.(this.lastError);
      return false;
    }
  }

  /** Feed an incoming VideoPacket (Annex-B H.264) into WebCodecs. */
  enqueuePacket(pkt: VideoPacket): void {
    this.totalRxFrames++;
    this.rxWindowCount++;

    if (pkt.width > 0 && pkt.height > 0) {
      this.pictureWidth = pkt.width;
      this.pictureHeight = pkt.height;
    }

    if (pkt.isSpsPpsOnly) {
      this.cachedSpsPps = pkt.data.slice();
      return;
    }

    const now = performance.now();
    const tsUs = pkt.timestampUsNumber ?? Number(pkt.timestampUs);
    const tsMs = pkt.timestampMs ?? tsUs / 1000;
    this.smoothness.onArrival(pkt.seq, tsMs, now);

    const ownSps = pkt.isKeyframe ? codecFromSps(pkt.data) : null;
    const codec = ownSps ?? (pkt.isKeyframe && this.cachedSpsPps ? codecFromSps(this.cachedSpsPps) : null);
    if (!this.ensureDecoder(codec) || !this.decoder) {
      this.drops.decoder++;
      return;
    }

    if (this.waitingForKeyframe && !pkt.isKeyframe) {
      this.drops.waiting_for_keyframe++;
      this.requestIdrThrottled("waiting_for_keyframe");
      return;
    }

    if (!pkt.isKeyframe && this.encodedCount >= MAX_ENCODED_QUEUE) {
      this.drops.backlog++;
      this.waitingForKeyframe = true;
      this.requestIdrThrottled("decode_queue_overflow");
      return;
    }

    if (this.waitingForKeyframe) {
      // The frames from before the gap would leave no room for the ones after this keyframe.
      this.drops.backlog += this.encodedCount;
      this.clearEncodedQueue();
    }

    let payload = pkt.data;
    if (pkt.isKeyframe && this.cachedSpsPps && ownSps === null) {
      const merged = new Uint8Array(this.cachedSpsPps.byteLength + payload.byteLength);
      merged.set(this.cachedSpsPps, 0);
      merged.set(payload, this.cachedSpsPps.byteLength);
      payload = merged;
    }

    this.pacer.onArrival(tsMs, now);
    try {
      this.pushEncoded(
        new EncodedVideoChunk({
          type: pkt.isKeyframe ? "key" : "delta",
          timestamp: tsUs,
          data: payload
        })
      );
    } catch (err) {
      this.onDecodeException(err);
      return;
    }
    if (pkt.isKeyframe) this.waitingForKeyframe = false;
    this.feedDecoder(now);
  }

  private pushEncoded(chunk: EncodedVideoChunk): void {
    if (this.encodedCount === this.encodedBuf.length) {
      const oldCap = this.encodedBuf.length;
      const newCap = oldCap * 2;
      const next = new Array<EncodedVideoChunk | undefined>(newCap);
      for (let i = 0; i < this.encodedCount; i++) {
        next[i] = this.encodedBuf[(this.encodedHead + i) & this.encodedMask];
      }
      this.encodedBuf = next;
      this.encodedHead = 0;
      this.encodedMask = newCap - 1;
    }
    this.encodedBuf[(this.encodedHead + this.encodedCount) & this.encodedMask] = chunk;
    this.encodedCount++;
  }

  private shiftEncoded(): EncodedVideoChunk {
    const chunk = this.encodedBuf[this.encodedHead]!;
    this.encodedBuf[this.encodedHead] = undefined;
    this.encodedHead = (this.encodedHead + 1) & this.encodedMask;
    this.encodedCount--;
    return chunk;
  }

  private clearEncodedQueue(): void {
    for (let i = 0; i < this.encodedCount; i++) {
      this.encodedBuf[(this.encodedHead + i) & this.encodedMask] = undefined;
    }
    this.encodedHead = 0;
    this.encodedCount = 0;
  }

  /**
   * When `"burst_drain"` is ON and a severe Wi-Fi burst backs up undecoded chunks while the page is actively drawing,
   * drop superseded decoded pictures from the pacer with hysteresis so the hardware decoder drains
   * the entire burst at full speed instead of filling MAX_ENCODED_QUEUE and triggering an IDR restart.
   */
  private drainPacerForBurst(now: number): void {
    if (!this.burstDrainEnabled) {
      this.burstDraining = false;
      return;
    }
    const isDrawing = this.rafId === null || now - this.rafRequestedAt <= DRAWING_ACTIVE_MS;
    if (!isDrawing) {
      this.burstDraining = false;
      return;
    }
    if (this.encodedCount >= BURST_DRAIN_ENTER_ENCODED) {
      this.burstDraining = true;
    } else if (this.encodedCount === 0 && this.inDecoder <= 1) {
      this.burstDraining = false;
    }
    if (this.burstDraining && this.pacer.depth > 1) {
      this.pacer.drop(1, (old) => this.skipFrame(old, "catch_up"), true);
    }
  }

  /** Gives the decoder as many frames as its picture pool can hold. Runs again whenever a picture is done. */
  private feedDecoder(now = performance.now()): void {
    this.drainPacerForBurst(now);
    while (this.encodedCount > 0 && this.decoder?.state === "configured") {
      // With `"burst_drain"` ON, only allow the larger priming window before the first decoded picture.
      // With `"burst_drain"` OFF (0.4.1), match 0.4.1's `pacer.depth === 0` priming rule.
      const limit = this.burstDrainEnabled
        ? !this.decodedAny
          ? MAX_IN_DECODER
          : MAX_DECODED
        : this.pacer.depth === 0
          ? MAX_IN_DECODER
          : MAX_DECODED;
      if (this.pacer.depth + this.inDecoder >= limit) return;
      const chunk = this.shiftEncoded();
      try {
        this.decoder.decode(chunk);
        this.inDecoder++;
      } catch (err) {
        this.onDecodeException(err);
      }
    }
  }

  private onDecodeException(err: unknown): void {
    this.drops.decoder++;
    this.dropEncoded();
    this.waitingForKeyframe = true;
    this.lastError = err instanceof Error ? err.message : "VideoDecoder.decode error";
    this.requestIdrThrottled("decode_exception");
  }

  private dropEncoded(): void {
    this.drops.decoder += this.encodedCount;
    this.clearEncodedQueue();
  }

  private handleDecodedFrame(frame: VideoFrame): void {
    const now = performance.now();
    this.inDecoder = Math.max(0, this.inDecoder - 1);
    this.decodedAny = true;
    this.pacer.push(frame, frame.timestamp / 1000, now);
    if (this.rafId !== null && now - this.rafRequestedAt > NOT_DRAWING_MS) {
      this.burstDraining = false;
      this.pacer.drop(1, (old) => this.skipFrame(old, "hidden"), false);
    } else {
      this.drainPacerForBurst(now);
    }
    this.scheduleRender();
    this.feedDecoder(now);
  }

  private skipFrame(frame: VideoFrame, reason: DropReason): void {
    frame.close();
    this.drops[reason]++;
  }

  private scheduleRender(): void {
    if (this.rafId !== null || this.pacer.depth === 0) return;
    this.rafRequestedAt = performance.now();
    this.rafId = window.requestAnimationFrame(() => {
      this.rafId = null;
      const now = performance.now();
      const frame = this.pacer.next(now, (old) => this.skipFrame(old, "catch_up"));
      if (frame) this.renderFrame(frame);
      this.feedDecoder(now);
      this.scheduleRender();
    });
  }

  private renderFrame(frame: VideoFrame): void {
    try {
      const fw = frame.displayWidth || frame.codedWidth || this.pictureWidth;
      const fh = frame.displayHeight || frame.codedHeight || this.pictureHeight;
      // Android Auto's picture can be smaller than the video. It is centered, with black margins around it.
      const hasMargins =
        this.pictureWidth > 0 &&
        this.pictureWidth <= fw &&
        this.pictureHeight > 0 &&
        this.pictureHeight <= fh;
      const shownW = hasMargins ? this.pictureWidth : fw;
      const shownH = hasMargins ? this.pictureHeight : fh;
      const dimsChanged = shownW !== this.videoWidth || shownH !== this.videoHeight;
      if (dimsChanged) {
        this.videoWidth = shownW;
        this.videoHeight = shownH;
        this.cachedDisplayRect = null;
      }

      // Backing store is maintained by ResizeObserver / window.resize; avoid 60Hz layout reflows here.
      if (this.canvas.width === 0 || this.canvas.height === 0) {
        this.syncBackingStore();
      }
      const cw = this.canvas.width;
      const ch = this.canvas.height;

      if (this.renderer === "webgl2" && this.gl && this.glProgram && this.glVao && this.glTexture && !this.contextLost) {
        const gl = this.gl;
        if (
          !this.glStateValid ||
          cw !== this.lastGlCw ||
          ch !== this.lastGlCh ||
          shownW !== this.lastGlShownW ||
          shownH !== this.lastGlShownH ||
          fw !== this.lastGlFw ||
          fh !== this.lastGlFh
        ) {
          const vp = computeAspectFitViewport(cw, ch, shownW, shownH);
          this.lastGlCw = cw;
          this.lastGlCh = ch;
          this.lastGlShownW = shownW;
          this.lastGlShownH = shownH;
          this.lastGlFw = fw;
          this.lastGlFh = fh;
          this.lastGlFullCanvas = vp.x === 0 && vp.y === 0 && vp.width === cw && vp.height === ch;
          this.glStateValid = true;
          gl.viewport(vp.x, ch - vp.y - vp.height, vp.width, vp.height);
          gl.uniform2f(this.glShown, shownW / fw, shownH / fh);
        }
        if (!this.lastGlFullCanvas) {
          gl.clear(gl.COLOR_BUFFER_BIT);
        }
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, frame);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      } else if (this.ctx2d) {
        const vp = computeAspectFitViewport(cw, ch, shownW, shownH);
        if (!(vp.x === 0 && vp.y === 0 && vp.width === cw && vp.height === ch)) {
          this.ctx2d.fillStyle = "#000000";
          this.ctx2d.fillRect(0, 0, cw, ch);
        }
        this.ctx2d.drawImage(
          frame,
          (fw - shownW) / 2,
          (fh - shownH) / 2,
          shownW,
          shownH,
          vp.x,
          vp.y,
          vp.width,
          vp.height
        );
      }

      this.totalRenderedFrames++;
      this.renderWindowCount++;
      this.smoothness.onDraw(frame.timestamp / 1000, performance.now());
      if (!this.hasActiveFrame) {
        this.hasActiveFrame = true;
        this.callbacks.onFirstFrame?.(this.videoWidth, this.videoHeight);
      } else if (dimsChanged) {
        this.callbacks.onVideoResize?.(this.videoWidth, this.videoHeight);
      }
    } finally {
      // Synchronous VideoFrame.close() immediately after draw to prevent decoder stalls
      frame.close();
    }
  }

  /** Return the exact CSS-pixel rectangle occupied by the aspect-fitted video inside the viewport. */
  getVideoDisplayRect(): DisplayRect {
    if (this.cachedDisplayRect !== null) {
      return this.cachedDisplayRect;
    }
    const rect = this.canvas.getBoundingClientRect();
    if (this.videoWidth <= 0 || this.videoHeight <= 0 || rect.width <= 0 || rect.height <= 0) {
      return { left: rect.left, top: rect.top, width: rect.width, height: rect.height };
    }
    const vp = computeAspectFitViewport(rect.width, rect.height, this.videoWidth, this.videoHeight);
    const computed: DisplayRect = {
      left: rect.left + vp.x,
      top: rect.top + vp.y,
      width: vp.width,
      height: vp.height
    };
    this.cachedDisplayRect = computed;
    return computed;
  }

  reset(): void {
    if (this.rafId !== null) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    this.pacer.drop(0, (frame) => frame.close());
    this.pacer.reset();
    this.smoothness.reset();
    this.clearEncodedQueue();
    this.burstDraining = false;
    this.closeDecoderOnly();
    this.waitingForKeyframe = true;
    this.cachedSpsPps = null;
    this.hasActiveFrame = false;
    this.cachedDisplayRect = null;
    this.rxWindowCount = 0;
    this.renderWindowCount = 0;
    this.rxFps = 0;
    this.renderFps = 0;
    this.lastFpsSampleAt = performance.now();
    this.clearCanvas();
  }

  sampleStats(): VideoStatsSnapshot {
    const now = performance.now();
    const dt = (now - this.lastFpsSampleAt) / 1000;
    if (dt >= 0.4) {
      this.rxFps = Math.round((this.rxWindowCount / dt) * 10) / 10;
      this.renderFps = Math.round((this.renderWindowCount / dt) * 10) / 10;
      this.rxWindowCount = 0;
      this.renderWindowCount = 0;
      this.lastFpsSampleAt = now;
    }
    return {
      supported: isWebCodecsSupported(),
      renderer: this.renderer,
      codec: this.codec,
      width: this.videoWidth,
      height: this.videoHeight,
      rxFps: this.rxFps,
      renderFps: this.renderFps,
      decodeQueueSize: this.decoder?.state === "configured" ? this.decoder.decodeQueueSize : 0,
      droppedFrames:
        this.drops.catch_up +
        this.drops.hidden +
        this.drops.backlog +
        this.drops.waiting_for_keyframe +
        this.drops.decoder,
      drops: { ...this.drops },
      bufferedFrames: this.encodedCount + this.inDecoder + this.pacer.depth,
      bufferDelayMs: Math.round(this.pacer.delayMs),
      totalRxFrames: this.totalRxFrames,
      totalRenderedFrames: this.totalRenderedFrames,
      waitingForKeyframe: this.waitingForKeyframe,
      hasActiveFrame: this.hasActiveFrame,
      lastError: this.lastError
    };
  }

  destroy(): void {
    this.reset();
    this.resizeObserver?.disconnect();
    if (this.windowResizeBound) {
      window.removeEventListener("resize", this.onWindowResize);
      window.removeEventListener("scroll", this.onWindowScroll);
      this.windowResizeBound = false;
    }
    this.canvas.removeEventListener("webglcontextlost", this.onContextLost);
    this.canvas.removeEventListener("webglcontextrestored", this.onContextRestored);
  }

  private closeDecoderOnly(): void {
    this.inDecoder = 0;
    if (this.decoder) {
      try {
        if (this.decoder.state !== "closed") {
          this.decoder.close();
        }
      } catch {
        // Ignore close errors
      }
      this.decoder = null;
    }
  }

  private clearCanvas(): void {
    if (this.renderer === "webgl2" && this.gl && !this.contextLost) {
      this.gl.viewport(0, 0, this.canvas.width, this.canvas.height);
      this.gl.clearColor(0, 0, 0, 1);
      this.gl.clear(this.gl.COLOR_BUFFER_BIT);
      this.invalidateGlGeometry();
    } else if (this.ctx2d) {
      this.ctx2d.fillStyle = "#000000";
      this.ctx2d.fillRect(0, 0, this.canvas.width, this.canvas.height);
    }
  }

  private requestIdrThrottled(reason: string): void {
    const now = performance.now();
    if (now - this.lastIdrReqAt >= IDR_THROTTLE_MS) {
      this.lastIdrReqAt = now;
      this.callbacks.onRequestIdr(reason);
    }
  }
}

function compileShader(
  gl: WebGL2RenderingContext,
  type: number,
  source: string
): WebGLShader | null {
  const shader = gl.createShader(type);
  if (!shader) return null;
  gl.shaderSource(shader, source);
  gl.compileShader(shader);
  if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
    gl.deleteShader(shader);
    return null;
  }
  return shader;
}

function computeAspectFitViewport(
  targetW: number,
  targetH: number,
  srcW: number,
  srcH: number
): { x: number; y: number; width: number; height: number } {
  if (srcW <= 0 || srcH <= 0 || targetW <= 0 || targetH <= 0) {
    return { x: 0, y: 0, width: targetW, height: targetH };
  }
  const targetAspect = targetW / targetH;
  const srcAspect = srcW / srcH;
  if (Math.abs(targetAspect - srcAspect) < 0.005) {
    return { x: 0, y: 0, width: targetW, height: targetH };
  }
  if (srcAspect > targetAspect) {
    const h = targetW / srcAspect;
    return { x: 0, y: (targetH - h) * 0.5, width: targetW, height: h };
  }
  const w = targetH * srcAspect;
  return { x: (targetW - w) * 0.5, y: 0, width: w, height: targetH };
}
