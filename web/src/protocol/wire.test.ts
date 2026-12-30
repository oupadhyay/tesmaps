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
  TOUCH_ACTION_PDOWN,
  VIDEO_FLAG_KEYFRAME,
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
    expect(pkt.timestampUs).toBe(1_234_567_890);
    expect(pkt.width).toBe(1920);
    expect(pkt.height).toBe(1080);
    expect(Array.from(pkt.data)).toEqual(Array.from(nalu));
  });

  it("finds the same frames however the stream is cut", () => {
    // Frames from empty to larger than the parser's first buffer, with timestamps above 32 bits.
    const sizes = [0, 1, 200, 70_000, 3, 1500, 300_000, 16, 90_000];
    const sent = sizes.map((size, i) => ({
      flags: i === 0 ? VIDEO_FLAG_KEYFRAME : 0,
      seq: 65_530 + i,
      timestampUs: 1_798_000_000_000_000n + BigInt(i),
      width: 1280,
      height: 720,
      data: Uint8Array.from({ length: size }, (_, k) => (k * 31 + i) & 0xff)
    }));
    const stream = Buffer.concat(sent.map(encodeVideoStreamFrame));

    for (const cut of [1, 3, 4, 5, 1200, 16_384, 65_536, 200_000, stream.length]) {
      const parser = new VideoStreamParser();
      const got: { ts: number; seq: number; data: Buffer }[] = [];
      for (let at = 0; at < stream.length; at += cut) {
        // The browser reuses its memory after the call, so nothing may still point into the chunk.
        const chunk = Uint8Array.from(stream.subarray(at, at + cut));
        parser.push(chunk, (payload) => {
          const packet = decodeVideoPacket(payload);
          got.push({ ts: packet.timestampUs, seq: packet.seq, data: Buffer.from(packet.data) });
        });
        chunk.fill(0xee);
      }
      expect(got.map((f) => f.ts)).toEqual(sent.map((f) => Number(f.timestampUs)));
      expect(got.map((f) => f.seq)).toEqual(sent.map((f) => f.seq & 0xffff));
      expect(got.every((f, i) => f.data.equals(sent[i]!.data))).toBe(true);
    }
  });

  it("reads the flag of a frame that had to wait for the link", () => {
    const packet = (flags: number) =>
      decodeVideoPacket(encodeVideoStreamFrame({ flags, seq: 1, timestampUs: 1n, width: 1280, height: 720, data: Uint8Array.of(1) }).subarray(4));
    expect([packet(0), packet(0x01), packet(0x04), packet(0x05)].map((p) => [p.isKeyframe, p.isAfterHold]))
      .toEqual([[false, false], [true, false], [false, true], [true, true]]);
  });

  it("refuses a frame length that cannot be right", () => {
    const parser = new VideoStreamParser();
    parser.push(Uint8Array.of(0xff, 0xff), () => {});
    expect(() => parser.push(Uint8Array.of(0xff, 0x7f), () => {})).toThrow("exceeds max");
  });
});
