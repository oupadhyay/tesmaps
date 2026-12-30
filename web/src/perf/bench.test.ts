import { afterEach, describe, it, vi } from "vitest";
import { TouchController } from "../input/touch.ts";
import {
  decodeVideoPacket,
  encodeVideoStreamFrame,
  VIDEO_FLAG_KEYFRAME,
  VideoStreamParser
} from "../protocol/wire.ts";
import { codecFromSps, VideoPipeline } from "../video/decoder.ts";
import { FramePacer } from "../video/pacer.ts";
import { carLikeSchedule, replay, type ReplayFrame } from "../video/replay.ts";

const RUN = process.env.TESMAPS_BENCH === "1";

function quantile(sorted: readonly number[], p: number): number {
  if (sorted.length === 0) return 0;
  return sorted[Math.min(sorted.length - 1, Math.floor((sorted.length - 1) * p))]!;
}

/** Realistic Dec-29-like burst/stall storm that triggered decode_queue_overflow IDR storms in 0.4.1. */
function severeBurstStormSchedule(): ReplayFrame[] {
  const refresh = 1000 / 60;
  const frames: ReplayFrame[] = [];
  let cursor = 0;
  for (let i = 0; i < 3600; i++) {
    const ts = i * refresh;
    // Every 8 seconds, simulate a 1600ms Wi-Fi stall followed by 96 frames arriving in a 40ms burst
    const cyclePos = ts % 8000;
    let at = ts + 8;
    if (cyclePos >= 4000 && cyclePos < 5600) {
      const burstStart = Math.floor(ts / 8000) * 8000 + 5600;
      const frac = (cyclePos - 4000) / 1600;
      at = burstStart + frac * 40;
    }
    at = Math.max(at, cursor);
    cursor = at;
    frames.push({ ts, at });
  }
  return frames;
}

describe.runIf(RUN)("tesmaps web performance benchmarks", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("benchmarks wire stream parsing + packet decode + SPS scan", () => {
    const frameBytes = 64 * 1024;
    const naluKey = new Uint8Array(frameBytes);
    naluKey.fill(0x22);
    naluKey.set([0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2a, 0, 0, 0, 1, 0x68, 0xce, 0, 0, 0, 1, 0x65], 0);
    const naluDelta = new Uint8Array(frameBytes);
    naluDelta.fill(0x33);
    naluDelta.set([0, 0, 0, 1, 0x41], 0);

    const keyWire = encodeVideoStreamFrame({
      flags: VIDEO_FLAG_KEYFRAME,
      seq: 1,
      timestampUs: 1_000_000n,
      width: 1920,
      height: 1080,
      data: naluKey
    });
    const deltaWire = encodeVideoStreamFrame({
      flags: 0,
      seq: 2,
      timestampUs: 1_016_667n,
      width: 1920,
      height: 1080,
      data: naluDelta
    });

    const parser = new VideoStreamParser();
    let sink = 0;

    // Warmup
    for (let i = 0; i < 300; i++) {
      const src = i % 60 === 0 ? keyWire : deltaWire;
      parser.push(src, (payload) => {
        const pkt = decodeVideoPacket(payload);
        if (pkt.isKeyframe) codecFromSps(pkt.data);
        sink += pkt.data.byteLength;
      });
    }

    const iterations = 4000;
    const memBefore = process.memoryUsage().heapUsed;
    const t0 = performance.now();
    for (let i = 0; i < iterations; i++) {
      const src = i % 60 === 0 ? keyWire : deltaWire;
      // Split into two realistic QUIC recv chunks (16KB + rest)
      parser.push(src.subarray(0, 16384), (payload) => {
        const pkt = decodeVideoPacket(payload);
        if (pkt.isKeyframe) codecFromSps(pkt.data);
        sink += pkt.seq;
      });
      parser.push(src.subarray(16384), (payload) => {
        const pkt = decodeVideoPacket(payload);
        if (pkt.isKeyframe) codecFromSps(pkt.data);
        sink += pkt.seq;
      });
    }
    const elapsedMs = performance.now() - t0;
    const memDelta = Math.max(0, process.memoryUsage().heapUsed - memBefore);

    console.log(
      `BENCH_JSON:${JSON.stringify({
        suite: "web_wire_parse",
        iterations,
        us_per_frame: Number(((elapsedMs * 1000) / iterations).toFixed(2)),
        heap_delta_bytes_per_frame: Number((memDelta / iterations).toFixed(1)),
        sink
      })}`
    );
  });

  it("benchmarks FramePacer CPU and car-like replay latency", () => {
    const pacer = new FramePacer<number>();
    const iterations = 10_000;
    const refresh = 1000 / 60;
    // Warmup
    for (let i = 0; i < 600; i++) {
      const ts = i * refresh;
      const at = ts + 8 + ((i * 7) % 19);
      pacer.onArrival(ts, at);
      pacer.push(i, ts, at);
      pacer.next(at + 2, () => {});
    }
    pacer.reset();

    const t0 = performance.now();
    let drawn = 0;
    for (let i = 0; i < iterations; i++) {
      const ts = i * refresh;
      const at = ts + 8 + ((i * 13) % 23);
      pacer.onArrival(ts, at);
      pacer.push(i, ts, at);
      if (pacer.next(at + 4, () => {}) !== null) drawn++;
    }
    const cpuMs = performance.now() - t0;

    console.log(
      `BENCH_JSON:${JSON.stringify({
        suite: "web_pacer_cpu",
        iterations,
        us_per_frame: Number(((cpuMs * 1000) / iterations).toFixed(2)),
        drawn
      })}`
    );

    const seeds = [1, 2, 3, 4, 5];
    const results = seeds.map((seed) => {
      const r = replay(
        carLikeSchedule(120, seed),
        (canvas, onRequestIdr) => new VideoPipeline(canvas, { onRequestIdr }),
        (name, value) => vi.stubGlobal(name, value)
      );
      vi.unstubAllGlobals();
      return r;
    });

    const avg = (pick: (r: (typeof results)[number]) => number) =>
      Number((results.reduce((s, r) => s + pick(r), 0) / results.length).toFixed(2));

    console.log(
      `BENCH_JSON:${JSON.stringify({
        suite: "web_car_replay",
        seeds: seeds.length,
        delay_p50_ms: avg((r) => r.delayP50),
        delay_p95_ms: avg((r) => r.delayP95),
        not_drawn_pct: avg((r) => r.notDrawnPercent),
        pauses: avg((r) => r.pauses),
        idr_requests: results.reduce((s, r) => s + r.keyframeRequests, 0)
      })}`
    );

    const storm = replay(
      severeBurstStormSchedule(),
      (canvas, onRequestIdr) => new VideoPipeline(canvas, { onRequestIdr }),
      (name, value) => vi.stubGlobal(name, value)
    );
    vi.unstubAllGlobals();

    console.log(
      `BENCH_JSON:${JSON.stringify({
        suite: "web_burst_storm_replay",
        received: storm.received,
        drawn: storm.drawn,
        not_drawn_pct: Number(storm.notDrawnPercent.toFixed(2)),
        delay_p50_ms: Number(storm.delayP50.toFixed(2)),
        delay_p95_ms: Number(storm.delayP95.toFixed(2)),
        pauses: storm.pauses,
        idr_requests: storm.keyframeRequests
      })}`
    );
  });

  it("benchmarks TouchController move dispatch latency and layout reflow reads", () => {
    let now = 0;
    let rafQueue: { at: number; cb: () => void }[] = [];
    vi.stubGlobal("performance", { now: () => now });
    vi.stubGlobal("window", {
      requestAnimationFrame: (cb: () => void) => {
        const at = (Math.floor(now / 16.6667) + 1) * 16.6667;
        rafQueue.push({ at, cb });
        return rafQueue.length;
      },
      cancelAnimationFrame: () => {
        rafQueue = [];
      }
    });

    const listeners = new Map<string, (ev: unknown) => void>();
    let rectReads = 0;
    const surface = {
      addEventListener: (type: string, fn: (ev: unknown) => void) => listeners.set(type, fn),
      removeEventListener: (type: string) => listeners.delete(type),
      setPointerCapture: () => {}
    } as unknown as HTMLElement;
    const overlay = { hidden: true } as unknown as HTMLElement;

    const delays: number[] = [];
    let lastEventTs = 0;
    const ctrl = new TouchController({
      surface,
      overlay,
      getDisplayRect: () => {
        rectReads++;
        return { left: 0, top: 0, width: 1280, height: 720 };
      },
      onSendTouch: () => {
        delays.push(now - lastEventTs);
      }
    });

    const fire = (type: string, x: number, y: number) => {
      lastEventTs = now;
      listeners.get(type)?.({
        pointerType: "touch",
        button: 0,
        pointerId: 1,
        clientX: x,
        clientY: y,
        timeStamp: now,
        preventDefault: () => {}
      });
    };

    const flushRafsUpTo = (target: number) => {
      while (rafQueue.length > 0 && rafQueue[0]!.at <= target) {
        const next = rafQueue.shift()!;
        now = next.at;
        next.cb();
      }
      now = target;
    };

    // Simulate 10 drags of 40 pointermoves spaced 8ms apart (125Hz touch digitizer)
    for (let drag = 0; drag < 10; drag++) {
      now = drag * 1000 + 2;
      fire("pointerdown", 100, 100);
      for (let step = 1; step <= 40; step++) {
        flushRafsUpTo(drag * 1000 + 2 + step * 8);
        fire("pointermove", 100 + step * 5, 100 + step * 2);
      }
      flushRafsUpTo(drag * 1000 + 350);
      fire("pointerup", 300, 180);
    }
    ctrl.destroy();

    delays.sort((a, b) => a - b);
    console.log(
      `BENCH_JSON:${JSON.stringify({
        suite: "web_touch_latency",
        events_sent: delays.length,
        delay_p50_ms: Number(quantile(delays, 0.5).toFixed(2)),
        delay_p95_ms: Number(quantile(delays, 0.95).toFixed(2)),
        delay_max_ms: Number(quantile(delays, 1).toFixed(2)),
        display_rect_reads: rectReads
      })}`
    );
  });
});
