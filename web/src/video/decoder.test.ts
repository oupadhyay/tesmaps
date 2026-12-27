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
    addEventListener: () => {}
  } as unknown as HTMLCanvasElement;
  return new VideoPipeline(canvas, { onRequestIdr });
}

describe("VideoPipeline bursts", () => {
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
});

describe("codec string", () => {
  afterEach(() => vi.unstubAllGlobals());
  // Start code, SPS (High profile, level 4.2), start code, IDR slice.
  const high42 = new Uint8Array([0, 0, 0, 1, 0x67, 0x64, 0x00, 0x2a, 0xac, 0, 0, 0, 1, 0x65, 1]);

  it("comes from the stream's SPS", () => {
    expect(codecFromSps(high42)).toBe("avc1.64002A");
    expect(codecFromSps(new Uint8Array([0, 0, 1, 0x65, 1, 2, 3, 4]))).toBeNull();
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
