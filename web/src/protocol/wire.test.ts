import { describe, expect, it } from "vitest";
import {
  AUDIO_FLAG_DUCK,
  AUDIO_FLAG_STEREO,
  AUDIO_MAGIC,
  AUDIO_STREAM_MEDIA,
  CTRL_TYPE_AUDIO,
  CTRL_TYPE_JSON,
  CTRL_TYPE_TOUCH,
  ControlStreamParser,
  decodeAudioPacket,
  decodeControlJson,
  decodeTouchPacket,
  decodeVideoPacket,
  encodeAudioPacket,
  encodeControlFrame,
  encodeControlJson,
  encodeTouchFrame,
  encodeVideoStreamFrame,
  isVideoPreset,
  TOUCH_ACTION_PDOWN,
  VIDEO_FLAG_KEYFRAME,
  videoPresetDimensions,
  VideoStreamParser
} from "./wire.ts";

describe("Phase 0 wire protocol framing", () => {
  it("round-trips JSON control messages across arbitrary byte chunk boundaries", () => {
    const f1 = encodeControlJson({ type: "ping", seq: 7, clientTsMs: 123456 });
    const f2 = encodeControlJson({
      type: "smoke_cmd",
      cmd: "set_video",
      width: 1920,
      height: 1080,
      fps: 60
    });
    const combined = new Uint8Array(f1.length + f2.length);
    combined.set(f1, 0);
    combined.set(f2, f1.length);

    const parser = new ControlStreamParser();
    const out: unknown[] = [];

    // Feed 1 byte at a time to stress-test header/payload boundary handling
    for (let i = 0; i < combined.length; i++) {
      parser.push(combined.subarray(i, i + 1), (frame) => {
        expect(frame.msgType).toBe(CTRL_TYPE_JSON);
        out.push(decodeControlJson(frame.payload));
      });
    }

    expect(out).toEqual([
      { type: "ping", seq: 7, clientTsMs: 123456 },
      { type: "smoke_cmd", cmd: "set_video", width: 1920, height: 1080, fps: 60 }
    ]);
  });

  it("encodes and decodes 0x10 multi-touch frames with exact byte layout", () => {
    const frame = encodeTouchFrame(TOUCH_ACTION_PDOWN, 1, [
      { pointerId: 0, xNorm: 1000, yNorm: 2000 },
      { pointerId: 1, xNorm: 65535, yNorm: 32768 }
    ]);

    // 5B outer header + 4B touch header + 2 * 8B pointers = 25 bytes
    expect(frame.byteLength).toBe(25);
    expect(frame[0]).toBe(CTRL_TYPE_TOUCH);
    expect(new DataView(frame.buffer).getUint32(1, true)).toBe(20);

    const parser = new ControlStreamParser();
    let decodedCount = 0;
    parser.push(frame, (f) => {
      expect(f.msgType).toBe(CTRL_TYPE_TOUCH);
      const pkt = decodeTouchPacket(f.payload);
      expect(pkt.action).toBe(TOUCH_ACTION_PDOWN);
      expect(pkt.actionIndex).toBe(1);
      expect(pkt.pointers).toEqual([
        { pointerId: 0, xNorm: 1000, yNorm: 2000 },
        { pointerId: 1, xNorm: 65535, yNorm: 32768 }
      ]);
      decodedCount++;
    });
    expect(decodedCount).toBe(1);
  });

  it("decodes 0x02 16-byte aligned PCM audio packets on the control bidi stream", () => {
    const samples = Int16Array.from([-32768, -1234, 0, 1234, 32767, 500]);
    const audioPayload = encodeAudioPacket({
      streamId: AUDIO_STREAM_MEDIA,
      flags: AUDIO_FLAG_STEREO | AUDIO_FLAG_DUCK,
      sampleRate: 48_000,
      timestampUs: 987_654_321_012n,
      pcm: samples
    });
    expect(audioPayload[0]).toBe(AUDIO_MAGIC);
    expect(audioPayload.byteLength).toBe(16 + samples.byteLength);

    const framed = encodeControlFrame(CTRL_TYPE_AUDIO, audioPayload);
    const parser = new ControlStreamParser();
    let parsedPcm: Int16Array | null = null;
    parser.push(framed, (f) => {
      expect(f.msgType).toBe(CTRL_TYPE_AUDIO);
      const pkt = decodeAudioPacket(f.payload);
      expect(pkt.streamId).toBe(AUDIO_STREAM_MEDIA);
      expect(pkt.codec).toBe(0);
      expect(pkt.stereo).toBe(true);
      expect(pkt.duck).toBe(true);
      expect(pkt.end).toBe(false);
      expect(pkt.sampleRate).toBe(48_000);
      expect(pkt.timestampUs).toBe(987_654_321_012n);
      parsedPcm = pkt.pcm;
    });
    expect(parsedPcm).not.toBeNull();
    expect(Array.from(parsedPcm!)).toEqual(Array.from(samples));
  });

  it("parses length-prefixed Video Uni Stream frames across split chunks", () => {
    const nalu = Uint8Array.of(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xe0, 0x1f);
    const raw = encodeVideoStreamFrame({
      flags: VIDEO_FLAG_KEYFRAME,
      seq: 42,
      timestampUs: 1_234_567_890n,
      width: 1920,
      height: 1080,
      data: nalu
    });

    const parser = new VideoStreamParser();
    const packets: ReturnType<typeof decodeVideoPacket>[] = [];
    // Split awkwardly right inside header & payload
    parser.push(raw.subarray(0, 3), (p) => packets.push(decodeVideoPacket(p)));
    parser.push(raw.subarray(3, 19), (p) => packets.push(decodeVideoPacket(p)));
    parser.push(raw.subarray(19), (p) => packets.push(decodeVideoPacket(p)));

    expect(packets).toHaveLength(1);
    const pkt = packets[0]!;
    expect(pkt.isKeyframe).toBe(true);
    expect(pkt.isSpsPpsOnly).toBe(false);
    expect(pkt.seq).toBe(42);
    expect(pkt.timestampUs).toBe(1_234_567_890n);
    expect(pkt.width).toBe(1920);
    expect(pkt.height).toBe(1080);
    expect(pkt.timestampUsNumber).toBe(1_234_567_890);
    expect(pkt.timestampMs).toBeCloseTo(1_234_567.89, 3);
    expect(Array.from(pkt.data)).toEqual(Array.from(nalu));
  });

  it("handles zero-copy fast path for back-to-back complete frames and 64-bit timestamps > 2^32", () => {
    const nalu1 = Uint8Array.of(0, 0, 0, 1, 0x65, 0x11, 0x22);
    const nalu2 = Uint8Array.of(0, 0, 0, 1, 0x41, 0x33, 0x44, 0x55);
    const bigTs = 0x1_0000_0005_0001n; // > 2^32 with odd microsecond to prove exact integer timestampUsNumber
    const f1 = encodeVideoStreamFrame({
      flags: VIDEO_FLAG_KEYFRAME,
      seq: 65535,
      timestampUs: bigTs,
      width: 1280,
      height: 720,
      data: nalu1
    });
    const f2 = encodeVideoStreamFrame({
      flags: 0,
      seq: 0,
      timestampUs: bigTs + 33_333n,
      width: 1280,
      height: 720,
      data: nalu2
    });
    const combined = new Uint8Array(f1.length + f2.length);
    combined.set(f1, 0);
    combined.set(f2, f1.length);

    const parser = new VideoStreamParser();
    const seen: { seq: number; tsUs: bigint; tsUsNum: number; tsMs: number; bytes: number[] }[] = [];
    parser.push(combined, (payload) => {
      const pkt = decodeVideoPacket(payload);
      seen.push({
        seq: pkt.seq,
        tsUs: pkt.timestampUs,
        tsUsNum: pkt.timestampUsNumber ?? -1,
        tsMs: pkt.timestampMs ?? -1,
        bytes: Array.from(pkt.data)
      });
    });

    expect(seen).toHaveLength(2);
    expect(seen[0]).toEqual({
      seq: 65535,
      tsUs: bigTs,
      tsUsNum: Number(bigTs),
      tsMs: Number(bigTs) / 1000,
      bytes: Array.from(nalu1)
    });
    expect(seen[1]).toEqual({
      seq: 0,
      tsUs: bigTs + 33_333n,
      tsUsNum: Number(bigTs + 33_333n),
      tsMs: Number(bigTs + 33_333n) / 1000,
      bytes: Array.from(nalu2)
    });
  });

  it("supports 1080p60, 720p60, and 720p30 video presets", () => {
    expect(isVideoPreset("1080p60")).toBe(true);
    expect(isVideoPreset("720p60")).toBe(true);
    expect(isVideoPreset("720p30")).toBe(true);
    expect(isVideoPreset("4k60")).toBe(false);
    expect(videoPresetDimensions("1080p60")).toEqual({ width: 1920, height: 1080, fps: 60 });
    expect(videoPresetDimensions("720p60")).toEqual({ width: 1280, height: 720, fps: 60 });
    expect(videoPresetDimensions("720p30")).toEqual({ width: 1280, height: 720, fps: 30 });
  });
});
