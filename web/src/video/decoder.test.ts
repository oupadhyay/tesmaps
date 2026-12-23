import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { VideoPacket } from "../protocol/wire.ts";
import { MAX_DECODE_QUEUE, VideoPipeline } from "./decoder.ts";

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

  it("decodes a burst that fits the backlog without asking for a keyframe", () => {
    const onIdr = vi.fn();
    const video = pipeline(onIdr);
    video.enqueuePacket(packet(true));
    for (let i = 0; i < MAX_DECODE_QUEUE; i++) video.enqueuePacket(packet(false));

    expect(decoded).toBe(MAX_DECODE_QUEUE + 1);
    expect(video.sampleStats().droppedFrames).toBe(0);
    expect(onIdr).not.toHaveBeenCalled();
  });

  it("skips to the next keyframe when the backlog overflows", () => {
    const reasons: string[] = [];
    const video = pipeline((reason) => reasons.push(reason));
    video.enqueuePacket(packet(true));
    for (let i = 0; i < MAX_DECODE_QUEUE + 5; i++) video.enqueuePacket(packet(false));

    expect(video.sampleStats().droppedFrames).toBe(5);
    expect(video.sampleStats().waitingForKeyframe).toBe(true);
    expect(reasons).toEqual(["decode_queue_overflow"]);

    video.enqueuePacket(packet(true));
    expect(video.sampleStats().waitingForKeyframe).toBe(false);
  });
});
