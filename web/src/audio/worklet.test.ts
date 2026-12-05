import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import vm from "node:vm";
import { describe, expect, it } from "vitest";
import {
  AUDIO_FLAG_DUCK,
  AUDIO_FLAG_END,
  AUDIO_FLAG_STEREO,
  AUDIO_STREAM_MEDIA,
  AUDIO_STREAM_SPEECH
} from "../protocol/wire.ts";

interface MockPort {
  onmessage: ((ev: { data: unknown }) => void) | null;
  posted: unknown[];
  postMessage: (msg: unknown) => void;
}

interface ProcessorInstance {
  port: MockPort;
  process: (inputs: Float32Array[][], outputs: Float32Array[][]) => boolean;
}

function loadAudioWorkletProcessor(sampleRate = 48_000): ProcessorInstance {
  const src = readFileSync(resolve(process.cwd(), "public/audio-worklet.js"), "utf8");
  let RegisteredCtor: (new () => ProcessorInstance) | null = null;

  class BaseAudioWorkletProcessor {
    port: MockPort = {
      onmessage: null,
      posted: [],
      postMessage(msg: unknown) {
        this.posted.push(msg);
      }
    };
  }

  const sandbox = {
    AudioWorkletProcessor: BaseAudioWorkletProcessor,
    sampleRate,
    registerProcessor: (name: string, ctor: new () => ProcessorInstance) => {
      if (name === "tesmaps-audio-processor") {
        RegisteredCtor = ctor;
      }
    }
  };
  vm.runInNewContext(src, sandbox);
  expect(RegisteredCtor).not.toBeNull();
  return new RegisteredCtor!();
}

function renderQuanta(proc: ProcessorInstance, count: number): { l: Float32Array; r: Float32Array } {
  const l = new Float32Array(count * 128);
  const r = new Float32Array(count * 128);
  const qL = new Float32Array(128);
  const qR = new Float32Array(128);
  for (let i = 0; i < count; i++) {
    qL.fill(0);
    qR.fill(0);
    expect(proc.process([], [[qL, qR]])).toBe(true);
    l.set(qL, i * 128);
    r.set(qR, i * 128);
  }
  return { l, r };
}

describe("AudioWorkletProcessor DSP behavior", () => {
  it("enforces 50 ms jitter prebuffer and plays 48 kHz stereo media", () => {
    const proc = loadAudioWorkletProcessor(48_000);

    // Push 20 ms of stereo media (960 frames) -> below 50 ms prebuffer, should remain silent
    const chunk20ms = new Int16Array(960 * 2);
    for (let i = 0; i < 960; i++) {
      chunk20ms[i * 2] = 16384; // +0.5 L
      chunk20ms[i * 2 + 1] = -16384; // -0.5 R
    }
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_MEDIA,
        sampleRate: 48_000,
        flags: AUDIO_FLAG_STEREO,
        pcm: chunk20ms
      }
    });

    const pre = renderQuanta(proc, 4);
    expect(Math.max(...pre.l.map(Math.abs))).toBe(0);

    // Push 40 ms more (total 60 ms >= 50 ms prebuffer) -> playback starts with fade-in to ±0.5
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_MEDIA,
        sampleRate: 48_000,
        flags: AUDIO_FLAG_STEREO,
        pcm: new Int16Array(chunk20ms)
      }
    });
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_MEDIA,
        sampleRate: 48_000,
        flags: AUDIO_FLAG_STEREO,
        pcm: new Int16Array(chunk20ms)
      }
    });

    const active = renderQuanta(proc, 2); // 256 samples (past 64-sample fade-in)
    expect(active.l[128]).toBeCloseTo(0.5, 3);
    expect(active.r[128]).toBeCloseTo(-0.5, 3);
  });

  it("upsamples 16 kHz mono speech 3x and ducks media by -12 dB", () => {
    const proc = loadAudioWorkletProcessor(48_000);

    // Fill 100 ms of constant +0.8 stereo media
    const media = new Int16Array(4800 * 2);
    media.fill(Math.round(0.8 * 32768));
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_MEDIA,
        sampleRate: 48_000,
        flags: AUDIO_FLAG_STEREO,
        pcm: media
      }
    });

    // Push 60 ms of 16 kHz mono silence-level speech with DUCK flag (960 src samples -> 2880 dst samples)
    const speech = new Int16Array(960);
    speech.fill(0);
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_SPEECH,
        sampleRate: 16_000,
        flags: AUDIO_FLAG_DUCK | AUDIO_FLAG_END,
        pcm: speech
      }
    });

    // Render 40 ms (15 quanta = 1920 samples, past 30 ms duck attack = 1440 samples)
    const out = renderQuanta(proc, 16);
    const expectedDucked = 0.8 * Math.pow(10, -12 / 20); // ~0.20095
    expect(out.l[out.l.length - 1]).toBeCloseTo(expectedDucked, 2);
  });

  it("soft-fades underruns instead of hard-stepping to zero", () => {
    const proc = loadAudioWorkletProcessor(48_000);

    // Push exactly 50 ms (2400 frames) of +0.5 mono media without END flag
    const media = new Int16Array(2400);
    media.fill(16384);
    proc.port.onmessage?.({
      data: {
        type: "pcm",
        streamId: AUDIO_STREAM_MEDIA,
        sampleRate: 48_000,
        flags: 0,
        pcm: media
      }
    });

    // Consume 2400 frames + 128 extra frames to observe the 64-sample soft-fade underrun
    const out = renderQuanta(proc, 20); // 2560 samples
    expect(out.l[2399]).toBeCloseTo(0.5, 3);
    // Right after buffer drains at sample 2400, soft-fade should decay smoothly instead of jumping to 0
    expect(out.l[2400]).toBeGreaterThan(0.45);
    expect(out.l[2432]).toBeGreaterThan(0.2);
    expect(out.l[2432]).toBeLessThan(0.3);
    expect(out.l[2470]).toBe(0);
  });
});
