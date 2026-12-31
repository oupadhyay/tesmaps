import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { VideoPacket } from "../protocol/wire.ts";
import { codecFromSps, FALLBACK_CODEC, MAX_ENCODED_QUEUE, VideoPipeline } from "./decoder.ts";

let decoded = 0;

class FakeVideoDecoder {
  state = "unconfigured";
  decodeQueueSize = 0;
  configure(): void {
    this.state = "configured";
  }
  decode(): void {
    decoded++;
    this.decodeQueueSize++;
  }
  close(): void {
    this.state = "closed";
  }
}

function packet(isKeyframe: boolean): VideoPacket {
  return {
    isKeyframe,
    isSpsPpsOnly: false,
    width: 1920,
    height: 1080,
    timestampUs: 0n,
    data: new Uint8Array([0, 0, 0, 1, isKeyframe ? 0x65 : 0x41])
  } as unknown as VideoPacket;
}

function pipeline(onRequestIdr: (reason: string) => void): VideoPipeline {
  const canvas = {
    width: 0,
    height: 0,
    clientWidth: 1920,
    clientHeight: 1080,
    getContext: () => null,
    addEventListener: () => {},
    removeEventListener: () => {}
  } as unknown as HTMLCanvasElement;
  return new VideoPipeline(canvas, { onRequestIdr });
}

function runSevereBurstScenario(enableBurstDrain: boolean) {
  let output: (frame: unknown) => void = () => {};
  const rafQueue: (() => void)[] = [];
  let now = 0;
  const decodedQueue: number[] = [];

  const winListeners = new Map<string, Set<() => void>>();
  vi.stubGlobal("performance", { now: () => now });
  vi.stubGlobal("window", {
    devicePixelRatio: 1,
    innerWidth: 1920,
    innerHeight: 1080,
    requestAnimationFrame: (cb: () => void) => {
      rafQueue.push(cb);
      return rafQueue.length;
    },
    cancelAnimationFrame: () => {
      rafQueue.length = 0;
    },
    addEventListener: (type: string, fn: () => void) => {
      let set = winListeners.get(type);
      if (!set) {
        set = new Set();
        winListeners.set(type, set);
      }
      set.add(fn);
    },
    removeEventListener: (type: string, fn: () => void) => {
      winListeners.get(type)?.delete(fn);
    }
  });
  vi.stubGlobal(
    "EncodedVideoChunk",
    class {
      timestamp: number;
      constructor(init: { timestamp: number }) {
        this.timestamp = init.timestamp;
      }
    }
  );
  vi.stubGlobal(
    "VideoDecoder",
    class extends FakeVideoDecoder {
      constructor(init: { output: (frame: unknown) => void }) {
        super();
        output = init.output;
      }
      override decode(chunk?: { timestamp: number }): void {
        super.decode();
        if (chunk) decodedQueue.push(chunk.timestamp);
      }
    }
  );

  const onIdr = vi.fn();
  const video = pipeline(onIdr);
  if (enableBurstDrain) {
    video.setFlags(new Set(["burst_drain"]));
  }

  // Prime decoder with first keyframe + draw so decodedAny = true.
  video.enqueuePacket({ ...packet(true), timestampUs: 0n });
  const firstTs = decodedQueue.shift()!;
  output({ timestamp: firstTs, displayWidth: 1920, displayHeight: 1080, close: () => {} });
  now = 16.67;
  rafQueue.shift()?.();

  // Feed a 120-frame burst (> MAX_ENCODED_QUEUE = 90) arriving across 120ms while decoder outputs at 3ms/frame.
  for (let i = 1; i <= 120; i++) {
    now = 2000 + i * 1;
    video.enqueuePacket({ ...packet(false), timestampUs: BigInt(i * 16_667) });
    if (i % 3 === 0 && decodedQueue.length > 0) {
      const ts = decodedQueue.shift()!;
      output({ timestamp: ts, displayWidth: 1920, displayHeight: 1080, close: () => {} });
    }
    if (i % 16 === 0) {
      rafQueue.shift()?.();
    }
  }

  const stats = video.sampleStats();
  video.destroy();
  return { onIdr, stats };
}

describe("VideoPipeline bursts & 'burst_drain' flag", () => {
  beforeEach(() => {
    decoded = 0;
    vi.stubGlobal("window", { devicePixelRatio: 1, innerWidth: 1920, innerHeight: 1080 });
    vi.stubGlobal("VideoDecoder", FakeVideoDecoder);
    vi.stubGlobal("EncodedVideoChunk", class {});
  });

  afterEach(() => vi.unstubAllGlobals());

  it("holds back a burst instead of asking for a keyframe", () => {
    const onIdr = vi.fn();
    const video = pipeline(onIdr);
    video.enqueuePacket(packet(true));
    for (let i = 1; i < 40; i++) video.enqueuePacket(packet(false));

    expect(decoded).toBeLessThan(20);
    expect(video.sampleStats().bufferedFrames).toBe(40);
    expect(video.sampleStats().droppedFrames).toBe(0);
    expect(onIdr).not.toHaveBeenCalled();
  });

  it("skips to the next keyframe when the backlog overflows", () => {
    const reasons: string[] = [];
    const video = pipeline((reason) => reasons.push(reason));
    video.enqueuePacket(packet(true));
    for (let i = 0; i < MAX_ENCODED_QUEUE + 40; i++) video.enqueuePacket(packet(false));

    expect(video.sampleStats().waitingForKeyframe).toBe(true);
    expect(video.sampleStats().drops.backlog).toBe(1);
    expect(video.sampleStats().drops.waiting_for_keyframe).toBeGreaterThan(0);
    expect(reasons).toEqual(["decode_queue_overflow"]);

    video.enqueuePacket(packet(true));
    expect(video.sampleStats().waitingForKeyframe).toBe(false);

    // The old backlog must not make the new frames overflow at once and ask for another keyframe.
    for (let i = 0; i < 40; i++) video.enqueuePacket(packet(false));
    expect(video.sampleStats().waitingForKeyframe).toBe(false);
    expect(reasons).toHaveLength(1);
  });

  it("keeps only the newest picture while the page is hidden", () => {
    let output: (frame: unknown) => void = () => {};
    let now = 0;
    vi.stubGlobal("performance", { now: () => now });
    vi.stubGlobal("window", { devicePixelRatio: 1, innerWidth: 1920, innerHeight: 1080, requestAnimationFrame: () => 1 });
    vi.stubGlobal(
      "VideoDecoder",
      class extends FakeVideoDecoder {
        constructor(init: { output: (frame: unknown) => void }) {
          super();
          output = init.output;
        }
      }
    );
    const video = pipeline(() => {});
    const frames = Array.from({ length: 60 }, (_, i) => ({ timestamp: i * 16_667, close: vi.fn() }));
    frames.forEach((frame, i) => {
      now = i * 16.667;
      video.enqueuePacket(packet(i === 0));
      output(frame);
    });
    expect(frames.filter((f) => f.close.mock.calls.length === 0)).toHaveLength(1);
    expect(video.sampleStats().drops.hidden).toBe(59);
  });

  it("matches 0.4.1 when 'burst_drain' is OFF: hits decode_queue_overflow instead of burst-draining", () => {
    const { onIdr, stats } = runSevereBurstScenario(false);
    expect(onIdr).toHaveBeenCalledWith("decode_queue_overflow");
    expect(stats.waitingForKeyframe).toBe(true);
    expect(stats.drops.backlog).toBeGreaterThan(0);
  });

  it("with 'burst_drain' ON, drains a severe 120-frame burst without decode_queue_overflow IDR storms", () => {
    const { onIdr, stats } = runSevereBurstScenario(true);
    expect(onIdr).not.toHaveBeenCalled();
    expect(stats.waitingForKeyframe).toBe(false);
    expect(stats.drops.backlog).toBe(0);
    expect(stats.drops.catch_up).toBeGreaterThan(0);
  });

  it("gates post-first-frame decoder priming window (16 vs 6 when pacer is empty) behind 'burst_drain'", () => {
    const runPrimingCheck = (enableBurstDrain: boolean) => {
      decoded = 0;
      let output: (frame: unknown) => void = () => {};
      const rafQueue: (() => void)[] = [];
      let now = 0;
      vi.stubGlobal("performance", { now: () => now });
      vi.stubGlobal("window", {
        devicePixelRatio: 1,
        innerWidth: 1920,
        innerHeight: 1080,
        requestAnimationFrame: (cb: () => void) => {
          rafQueue.push(cb);
          return rafQueue.length;
        },
        cancelAnimationFrame: () => {}
      });
      vi.stubGlobal(
        "VideoDecoder",
        class extends FakeVideoDecoder {
          constructor(init: { output: (frame: unknown) => void }) {
            super();
            output = init.output;
          }
        }
      );

      const video = pipeline(() => {});
      if (enableBurstDrain) video.setFlags(new Set(["burst_drain"]));
      // Decode and draw 1st frame so decodedAny = true AND pacer.depth returns to 0.
      video.enqueuePacket(packet(true));
      output({ timestamp: 0, displayWidth: 1920, displayHeight: 1080, close: () => {} });
      now = 16.67;
      rafQueue.shift()?.();

      const beforeBurstDecoded = decoded;
      // Enqueue 12 frames without decoder producing output yet -> tests inDecoder limit when pacer.depth === 0.
      for (let i = 1; i <= 12; i++) {
        video.enqueuePacket({ ...packet(false), timestampUs: BigInt(i * 16_667) });
      }
      const fed = decoded - beforeBurstDecoded;
      video.destroy();
      return fed;
    };

    // 0.4.1 default (burst_drain OFF): pacer.depth === 0 allows up to MAX_IN_DECODER (16) -> all 12 fed.
    expect(runPrimingCheck(false)).toBe(12);
    // burst_drain ON: decodedAny is true -> capped at MAX_DECODED (6).
    expect(runPrimingCheck(true)).toBe(6);
  });
});

describe("codec string & always-on WebGL2/DisplayRect efficiency", () => {
  afterEach(() => vi.unstubAllGlobals());
  // Start code, SPS (High profile, level 4.2), start code, IDR slice.
  const high42 = new Uint8Array([0, 0, 0, 1, 0x67, 0x64, 0x00, 0x2a, 0xac, 0, 0, 0, 1, 0x65, 1]);

  it("comes from the stream's SPS", () => {
    expect(codecFromSps(high42)).toBe("avc1.64002A");
    expect(codecFromSps(new Uint8Array([0, 0, 1, 0x65, 1, 2, 3, 4]))).toBeNull();
    // 3-byte start code SPS after an AUD NALU (type 9)
    expect(codecFromSps(new Uint8Array([0, 0, 1, 0x09, 0x10, 0, 0, 1, 0x67, 0x42, 0xe0, 0x1f]))).toBe("avc1.42E01F");
    // Early exit at VCL slice (type 1 / 5) ignores accidental start-code bytes inside slice entropy data
    expect(
      codecFromSps(new Uint8Array([0, 0, 0, 1, 0x41, 0x99, 0, 0, 1, 0x67, 0x64, 0x00, 0x2a]))
    ).toBeNull();
  });

  it("caches WebGL2 state, skips fullscreen gl.clear, keeps desynchronized off, and avoids per-frame reflows", () => {
    let output: (frame: unknown) => void = () => {};
    const rafQueue: (() => void)[] = [];
    let now = 0;

    const winListeners = new Map<string, Set<() => void>>();
    vi.stubGlobal("performance", { now: () => now });
    vi.stubGlobal("window", {
      devicePixelRatio: 1,
      innerWidth: 1920,
      innerHeight: 1080,
      requestAnimationFrame: (cb: () => void) => {
        rafQueue.push(cb);
        return rafQueue.length;
      },
      cancelAnimationFrame: () => {
        rafQueue.length = 0;
      },
      addEventListener: (type: string, fn: () => void) => {
        let set = winListeners.get(type);
        if (!set) {
          set = new Set();
          winListeners.set(type, set);
        }
        set.add(fn);
      },
      removeEventListener: (type: string, fn: () => void) => {
        winListeners.get(type)?.delete(fn);
      }
    });
    vi.stubGlobal("EncodedVideoChunk", class {});
    vi.stubGlobal(
      "VideoDecoder",
      class extends FakeVideoDecoder {
        constructor(init: { output: (frame: unknown) => void }) {
          super();
          output = init.output;
        }
      }
    );

    const glCalls: Record<string, number> = {};
    const count = (name: string) => {
      glCalls[name] = (glCalls[name] ?? 0) + 1;
    };
    const fakeGl = {
      VERTEX_SHADER: 1,
      FRAGMENT_SHADER: 2,
      COMPILE_STATUS: 3,
      LINK_STATUS: 4,
      FRAMEBUFFER: 5,
      TEXTURE_2D: 6,
      TEXTURE_WRAP_S: 7,
      TEXTURE_WRAP_T: 8,
      TEXTURE_MIN_FILTER: 9,
      TEXTURE_MAG_FILTER: 10,
      CLAMP_TO_EDGE: 11,
      LINEAR: 12,
      TEXTURE0: 13,
      RGBA: 14,
      UNSIGNED_BYTE: 15,
      COLOR_BUFFER_BIT: 16,
      TRIANGLE_STRIP: 17,
      createShader: () => ({}),
      shaderSource: () => {},
      compileShader: () => {},
      getShaderParameter: () => true,
      deleteShader: () => {},
      createProgram: () => ({}),
      attachShader: () => {},
      linkProgram: () => {},
      getProgramParameter: () => true,
      deleteProgram: () => {},
      createVertexArray: () => ({}),
      createTexture: () => ({}),
      getUniformLocation: (_p: unknown, name: string) => ({ name }),
      bindFramebuffer: () => count("bindFramebuffer"),
      clearColor: () => count("clearColor"),
      clear: () => count("clear"),
      viewport: () => count("viewport"),
      useProgram: () => count("useProgram"),
      uniform1i: () => count("uniform1i"),
      uniform2f: () => count("uniform2f"),
      bindVertexArray: () => count("bindVertexArray"),
      activeTexture: () => count("activeTexture"),
      bindTexture: () => count("bindTexture"),
      texParameteri: () => {},
      texImage2D: () => count("texImage2D"),
      drawArrays: () => count("drawArrays")
    };

    let glContextOptions: Record<string, unknown> | undefined;
    let clientDimReads = 0;
    let rectReads = 0;
    const canvas = {
      width: 0,
      height: 0,
      get clientWidth() {
        clientDimReads++;
        return 1920;
      },
      get clientHeight() {
        clientDimReads++;
        return 1080;
      },
      getBoundingClientRect: () => {
        rectReads++;
        return { left: 0, top: 0, width: 1920, height: 1080 };
      },
      getContext: (kind: string, opts?: Record<string, unknown>) => {
        if (kind === "webgl2") {
          glContextOptions = opts;
          return fakeGl;
        }
        return null;
      },
      addEventListener: () => {},
      removeEventListener: () => {}
    } as unknown as HTMLCanvasElement;

    const video = new VideoPipeline(canvas, { onRequestIdr: () => {} });
    // Strictly verify desynchronized is NOT enabled (prevents canvas flicker).
    expect(glContextOptions?.desynchronized).not.toBe(true);

    const initClientReads = clientDimReads;
    const initClears = glCalls.clear ?? 0;
    const initUseProgram = glCalls.useProgram ?? 0;
    const initBindVao = glCalls.bindVertexArray ?? 0;
    const initBindTex = glCalls.bindTexture ?? 0;

    // Render 5 steady fullscreen 1920x1080 frames.
    for (let i = 0; i < 5; i++) {
      now = i * 16.67;
      video.enqueuePacket({ ...packet(i === 0), timestampUs: BigInt(Math.round(now * 1000)) });
      output({
        timestamp: Math.round(now * 1000),
        displayWidth: 1920,
        displayHeight: 1080,
        close: () => {}
      });
      now += 16.67;
      rafQueue.shift()?.();
    }

    // Zero clientWidth/clientHeight reflow reads during 5 rendered frames!
    expect(clientDimReads).toBe(initClientReads);
    // Zero per-frame gl.clear on matching fullscreen aspect!
    expect(glCalls.clear ?? 0).toBe(initClears);
    // Cached program/VAO/texture bound only once at init!
    expect(glCalls.useProgram).toBe(initUseProgram);
    expect(glCalls.bindVertexArray).toBe(initBindVao);
    expect(glCalls.bindTexture).toBe(initBindTex);
    // Viewport and uShown set only once on the first frame (not all 5)!
    expect(glCalls.uniform2f).toBe(1);
    expect(glCalls.texImage2D).toBe(5);
    expect(glCalls.drawArrays).toBe(5);

    // getVideoDisplayRect caches getBoundingClientRect across repeated calls until syncBackingStore or scroll.
    const r1 = video.getVideoDisplayRect();
    const r2 = video.getVideoDisplayRect();
    expect(r1).toEqual({ left: 0, top: 0, width: 1920, height: 1080 });
    expect(r2).toEqual(r1);
    expect(rectReads).toBe(1);
    video.syncBackingStore();
    video.getVideoDisplayRect();
    expect(rectReads).toBe(2);
    for (const fn of winListeners.get("scroll") ?? []) fn();
    video.getVideoDisplayRect();
    expect(rectReads).toBe(3);

    video.destroy();
    expect(winListeners.get("scroll")?.size ?? 0).toBe(0);
    expect(winListeners.get("resize")?.size ?? 0).toBe(0);
  });

  it("nulls stale WebGL2 handles safely when context restore fails to reinitialize resources", () => {
    let output: (frame: unknown) => void = () => {};
    const rafQueue: (() => void)[] = [];
    const canvasListeners = new Map<string, (ev: Event) => void>();
    let failProgram = false;
    let drawCalls = 0;

    vi.stubGlobal("performance", { now: () => 0 });
    vi.stubGlobal("window", {
      devicePixelRatio: 1,
      innerWidth: 1920,
      innerHeight: 1080,
      requestAnimationFrame: (cb: () => void) => {
        rafQueue.push(cb);
        return rafQueue.length;
      },
      cancelAnimationFrame: () => {
        rafQueue.length = 0;
      }
    });
    vi.stubGlobal("EncodedVideoChunk", class {});
    vi.stubGlobal(
      "VideoDecoder",
      class extends FakeVideoDecoder {
        constructor(init: { output: (frame: unknown) => void }) {
          super();
          output = init.output;
        }
      }
    );

    const fakeGl = {
      VERTEX_SHADER: 1,
      FRAGMENT_SHADER: 2,
      COMPILE_STATUS: 3,
      LINK_STATUS: 4,
      FRAMEBUFFER: 5,
      TEXTURE_2D: 6,
      TEXTURE_WRAP_S: 7,
      TEXTURE_WRAP_T: 8,
      TEXTURE_MIN_FILTER: 9,
      TEXTURE_MAG_FILTER: 10,
      CLAMP_TO_EDGE: 11,
      LINEAR: 12,
      TEXTURE0: 13,
      RGBA: 14,
      UNSIGNED_BYTE: 15,
      COLOR_BUFFER_BIT: 16,
      TRIANGLE_STRIP: 17,
      createShader: () => ({}),
      shaderSource: () => {},
      compileShader: () => {},
      getShaderParameter: () => true,
      deleteShader: () => {},
      createProgram: () => (failProgram ? null : {}),
      attachShader: () => {},
      linkProgram: () => {},
      getProgramParameter: () => true,
      deleteProgram: () => {},
      createVertexArray: () => ({}),
      deleteVertexArray: () => {},
      createTexture: () => ({}),
      deleteTexture: () => {},
      getUniformLocation: () => ({}),
      bindFramebuffer: () => {},
      clearColor: () => {},
      clear: () => {},
      viewport: () => {},
      useProgram: () => {},
      uniform1i: () => {},
      uniform2f: () => {},
      bindVertexArray: () => {},
      activeTexture: () => {},
      bindTexture: () => {},
      texParameteri: () => {},
      texImage2D: () => {},
      drawArrays: () => {
        drawCalls++;
      }
    };

    const canvas = {
      width: 0,
      height: 0,
      clientWidth: 1920,
      clientHeight: 1080,
      getContext: (kind: string) => (kind === "webgl2" ? fakeGl : null),
      addEventListener: (type: string, fn: (ev: Event) => void) => canvasListeners.set(type, fn),
      removeEventListener: (type: string) => canvasListeners.delete(type)
    } as unknown as HTMLCanvasElement;

    const video = new VideoPipeline(canvas, { onRequestIdr: () => {} });
    canvasListeners.get("webglcontextlost")?.({ preventDefault: () => {} } as Event);
    failProgram = true;
    canvasListeners.get("webglcontextrestored")?.({} as Event);

    const close = vi.fn();
    video.enqueuePacket(packet(true));
    output({ timestamp: 0, displayWidth: 1920, displayHeight: 1080, close });
    rafQueue.shift()?.();

    // Must not draw using stale handles, and must still close the decoded VideoFrame.
    expect(drawCalls).toBe(0);
    expect(close).toHaveBeenCalledTimes(1);
    video.destroy();
  });

  it("falls back when the browser refuses it, and does not try it again", () => {
    vi.stubGlobal("window", { devicePixelRatio: 1, innerWidth: 1920, innerHeight: 1080 });
    vi.stubGlobal("EncodedVideoChunk", class {});
    const configured: string[] = [];
    let fail: (err: Error) => void = () => {};
    vi.stubGlobal(
      "VideoDecoder",
      class {
        state = "unconfigured";
        constructor(init: { error: (err: Error) => void }) {
          fail = (err) => {
            this.state = "closed";
            init.error(err);
          };
        }
        configure(config: { codec: string }): void {
          configured.push(config.codec);
          this.state = "configured";
        }
        decode(): void {}
        close(): void {
          this.state = "closed";
        }
      }
    );
    const video = pipeline(() => {});
    const key = { ...packet(true), data: high42 } as VideoPacket;
    video.enqueuePacket(key);
    fail(new Error("Unsupported configuration"));
    video.enqueuePacket(key);
    video.enqueuePacket(key);
    expect(configured).toEqual(["avc1.64002A", FALLBACK_CODEC]);
  });
});
