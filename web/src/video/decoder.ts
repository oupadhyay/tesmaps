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
/** The browser stops drawing hidden pages. Keep decoding, but hold only the newest picture. */
const NOT_DRAWING_MS = 500;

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

/** Builds the codec string from the first SPS in an Annex-B buffer, or returns null if it has none. */
export function codecFromSps(data: Uint8Array): string | null {
  for (let i = 0; i + 6 < data.length; i++) {
    if (data[i] !== 0 || data[i + 1] !== 0 || data[i + 2] !== 1 || (data[i + 3]! & 0x1f) !== 7) continue;
    // Profile, constraint flags and level are the first three bytes of the SPS.
    const bytes = data.subarray(i + 4, i + 7);
    return `avc1.${Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("").toUpperCase()}`;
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

  private readonly encoded: EncodedVideoChunk[] = [];
  /** Frames given to the decoder that have not come out yet. */
  private inDecoder = 0;
  private readonly pacer = new FramePacer<VideoFrame>();
  readonly smoothness = new SmoothnessMeter();
  private rafRequestedAt = 0;
  private rafId: number | null = null;
  private resizeObserver: ResizeObserver | null = null;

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

  private readonly onResize = () => this.syncBackingStore();

  private readonly onContextLost = (ev: Event) => {
    ev.preventDefault();
    this.contextLost = true;
  };

  private readonly onContextRestored = () => {
    this.contextLost = false;
    this.initWebGL2Resources();
  };

  constructor(canvas: HTMLCanvasElement, callbacks: VideoDecoderCallbacks) {
    this.canvas = canvas;
    this.callbacks = callbacks;
    this.initRenderer();
    this.syncBackingStore();

    if (typeof ResizeObserver !== "undefined") {
      this.resizeObserver = new ResizeObserver(this.onResize);
      this.resizeObserver.observe(this.canvas);
    }
    // For another pixel ratio, which leaves the size in CSS pixels as it is.
    window.addEventListener?.("resize", this.onResize);
    this.canvas.addEventListener("webglcontextlost", this.onContextLost);
    this.canvas.addEventListener("webglcontextrestored", this.onContextRestored);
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
      gl.deleteProgram(prog);
      return false;
    }

    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.bindTexture(gl.TEXTURE_2D, null);

    gl.useProgram(prog);
    const loc = gl.getUniformLocation(prog, "uTex");
    if (loc) gl.uniform1i(loc, 0);

    this.glShown = gl.getUniformLocation(prog, "uShown");
    this.glProgram = prog;
    this.glVao = vao;
    this.glTexture = tex;
    this.clearCanvas();
    return true;
  }

  syncBackingStore(): void {
    const dpr = Math.max(1, window.devicePixelRatio || 1);
    const cssW = Math.max(1, this.canvas.clientWidth || window.innerWidth);
    const cssH = Math.max(1, this.canvas.clientHeight || window.innerHeight);
    const targetW = Math.round(cssW * dpr);
    const targetH = Math.round(cssH * dpr);
    if (this.canvas.width !== targetW || this.canvas.height !== targetH) {
      this.canvas.width = targetW;
      this.canvas.height = targetH;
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
    this.smoothness.onArrival(pkt.seq, pkt.timestampUs / 1000, now, pkt.isAfterHold);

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

    if (!pkt.isKeyframe && this.encoded.length >= MAX_ENCODED_QUEUE) {
      this.drops.backlog++;
      this.waitingForKeyframe = true;
      this.requestIdrThrottled("decode_queue_overflow");
      return;
    }

    if (this.waitingForKeyframe) {
      // The frames from before the gap would leave no room for the ones after this keyframe.
      this.drops.backlog += this.encoded.length;
      this.encoded.length = 0;
    }

    let payload = pkt.data;
    if (pkt.isKeyframe && this.cachedSpsPps && ownSps === null) {
      const merged = new Uint8Array(this.cachedSpsPps.byteLength + payload.byteLength);
      merged.set(this.cachedSpsPps, 0);
      merged.set(payload, this.cachedSpsPps.byteLength);
      payload = merged;
    }

    this.pacer.onArrival(pkt.timestampUs / 1000, now);
    try {
      this.encoded.push(
        new EncodedVideoChunk({
          type: pkt.isKeyframe ? "key" : "delta",
          timestamp: pkt.timestampUs,
          data: payload
        })
      );
    } catch (err) {
      this.onDecodeException(err);
      return;
    }
    if (pkt.isKeyframe) this.waitingForKeyframe = false;
    this.feedDecoder();
  }

  /** Gives the decoder as many frames as its picture pool can hold. Runs again whenever a picture is done. */
  private feedDecoder(): void {
    while (this.encoded.length > 0 && this.decoder?.state === "configured") {
      const limit = this.pacer.depth === 0 ? MAX_IN_DECODER : MAX_DECODED;
      if (this.pacer.depth + this.inDecoder >= limit) return;
      const chunk = this.encoded.shift()!;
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
    this.drops.decoder += this.encoded.length;
    this.encoded.length = 0;
  }

  private handleDecodedFrame(frame: VideoFrame): void {
    const now = performance.now();
    this.inDecoder = Math.max(0, this.inDecoder - 1);
    this.decodedAny = true;
    this.pacer.push(frame, frame.timestamp / 1000, now);
    if (this.rafId !== null && now - this.rafRequestedAt > NOT_DRAWING_MS) {
      this.pacer.drop(1, (old) => this.skipFrame(old, "hidden"));
    }
    this.scheduleRender();
    this.feedDecoder();
  }

  private skipFrame(frame: VideoFrame, reason: DropReason): void {
    frame.close();
    this.drops[reason]++;
  }

  private scheduleRender(): void {
    if (this.rafId !== null || this.pacer.depth === 0) return;
    this.rafRequestedAt = performance.now();
    this.rafId = window.requestAnimationFrame((refreshAt) => {
      this.rafId = null;
      // The time of the refresh itself, because this callback can run late when the page is busy.
      const frame = this.pacer.next(refreshAt, (old) => this.skipFrame(old, "catch_up"));
      if (frame) this.renderFrame(frame);
      this.feedDecoder();
      this.scheduleRender();
    });
  }

  private renderFrame(frame: VideoFrame): void {
    try {
      const fw = frame.displayWidth || frame.codedWidth || this.pictureWidth;
      const fh = frame.displayHeight || frame.codedHeight || this.pictureHeight;
      // Android Auto's picture can be smaller than the video. It is centered, with black margins around it.
      const hasMargins = this.pictureWidth > 0 && this.pictureWidth <= fw && this.pictureHeight > 0 && this.pictureHeight <= fh;
      const shownW = hasMargins ? this.pictureWidth : fw;
      const shownH = hasMargins ? this.pictureHeight : fh;
      this.videoWidth = shownW;
      this.videoHeight = shownH;

      const cw = this.canvas.width;
      const ch = this.canvas.height;
      const vp = computeAspectFitViewport(cw, ch, shownW, shownH);

      if (this.renderer === "webgl2" && this.gl && this.glProgram && this.glVao && this.glTexture && !this.contextLost) {
        const gl = this.gl;
        gl.bindFramebuffer(gl.FRAMEBUFFER, null);
        gl.viewport(0, 0, cw, ch);
        gl.clearColor(0, 0, 0, 1);
        gl.clear(gl.COLOR_BUFFER_BIT);

        gl.viewport(vp.x, ch - vp.y - vp.height, vp.width, vp.height);
        gl.useProgram(this.glProgram);
        gl.uniform2f(this.glShown, shownW / fw, shownH / fh);
        gl.bindVertexArray(this.glVao);
        gl.activeTexture(gl.TEXTURE0);
        gl.bindTexture(gl.TEXTURE_2D, this.glTexture);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, frame);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      } else if (this.ctx2d) {
        this.ctx2d.fillStyle = "#000000";
        this.ctx2d.fillRect(0, 0, cw, ch);
        this.ctx2d.drawImage(frame, (fw - shownW) / 2, (fh - shownH) / 2, shownW, shownH, vp.x, vp.y, vp.width, vp.height);
      }

      this.totalRenderedFrames++;
      this.renderWindowCount++;
      this.smoothness.onDraw(frame.timestamp / 1000, performance.now());
      if (!this.hasActiveFrame) {
        this.hasActiveFrame = true;
        this.callbacks.onFirstFrame?.(this.videoWidth, this.videoHeight);
      }
    } finally {
      // Synchronous VideoFrame.close() immediately after draw to prevent decoder stalls
      frame.close();
    }
  }

  /** Return the exact CSS-pixel rectangle occupied by the aspect-fitted video inside the viewport. */
  getVideoDisplayRect(): DisplayRect {
    const rect = this.canvas.getBoundingClientRect();
    if (this.videoWidth <= 0 || this.videoHeight <= 0 || rect.width <= 0 || rect.height <= 0) {
      return { left: rect.left, top: rect.top, width: rect.width, height: rect.height };
    }
    const vp = computeAspectFitViewport(rect.width, rect.height, this.videoWidth, this.videoHeight);
    return {
      left: rect.left + vp.x,
      top: rect.top + vp.y,
      width: vp.width,
      height: vp.height
    };
  }

  reset(): void {
    if (this.rafId !== null) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    this.pacer.drop(0, (frame) => frame.close());
    this.pacer.reset();
    this.smoothness.reset();
    this.encoded.length = 0;
    this.closeDecoderOnly();
    this.waitingForKeyframe = true;
    this.cachedSpsPps = null;
    this.hasActiveFrame = false;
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
      droppedFrames: Object.values(this.drops).reduce((sum, n) => sum + n, 0),
      drops: { ...this.drops },
      bufferedFrames: this.encoded.length + this.inDecoder + this.pacer.depth,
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
    window.removeEventListener?.("resize", this.onResize);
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
