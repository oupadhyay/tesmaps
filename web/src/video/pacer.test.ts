import { afterEach, describe, expect, it, vi } from "vitest";
import type { PageFlag } from "../net/mode.ts";
import { VideoPipeline } from "./decoder.ts";
import { FramePacer, LOW_LATENCY_MAX_TARGET_DELAY_MS, MAX_TARGET_DELAY_MS } from "./pacer.ts";
import { carLikeSchedule, replay, type ReplayFrame } from "./replay.ts";

const REFRESH = 1000 / 60;

/** Plays frames that decode at once. Returns [timestamp, draw time] of each drawn frame. */
function play(
  frames: readonly ReplayFrame[],
  until: number,
  lowLatency = false
): { drawn: [number, number][]; skipped: number; pacer: FramePacer<number> } {
  const pacer = new FramePacer<number>({ lowLatency });
  const drawn: [number, number][] = [];
  let skipped = 0;
  let next = 0;
  for (let now = 0; now < until; now += REFRESH) {
    for (; next < frames.length && frames[next]!.at <= now; next++) {
      const { ts, at } = frames[next]!;
      pacer.onArrival(ts, at);
      pacer.push(ts, ts, at);
    }
    const frame = pacer.next(now, () => skipped++);
    if (frame !== null) drawn.push([frame, now]);
  }
  return { drawn, skipped, pacer };
}

const steady = (count: number, delay: (i: number) => number): ReplayFrame[] => {
  let last = 0;
  return Array.from({ length: count }, (_, i) => {
    last = Math.max(last, i * REFRESH + delay(i));
    return { ts: i * REFRESH, at: last };
  });
};

describe("FramePacer (0.4.1 default / 'pacer' OFF)", () => {
  it("defaults to lowLatency=false with 0.4.1 MAX_TARGET_DELAY_MS = 50", () => {
    const pacer = new FramePacer<number>();
    expect(pacer.isLowLatency).toBe(false);
    expect(MAX_TARGET_DELAY_MS).toBe(50);
  });

  it("adds no delay on an even link", () => {
    const { drawn, skipped, pacer } = play(steady(300, () => 5), 5100);
    expect(skipped).toBe(0);
    expect(drawn).toHaveLength(300);
    expect(pacer.targetDelayMs).toBeLessThan(1);
    expect(Math.max(...drawn.map(([ts, at]) => at - ts))).toBeLessThan(5 + 2 * REFRESH);
  });

  it("draws frames that arrive in pairs one at a time", () => {
    const { drawn, skipped } = play(steady(300, (i) => (i % 2 === 0 ? REFRESH : 0) + 5), 5200);
    expect(skipped).toBe(0);
    expect(drawn).toHaveLength(300);
  });

  it("caps target delay at 50 ms (0.4.1) rather than 36 ms", () => {
    const { pacer } = play(steady(300, (i) => (i % 5 === 0 ? 250 : 0)), 5000, false);
    expect(pacer.targetDelayMs).toBe(MAX_TARGET_DELAY_MS);
    expect(pacer.targetDelayMs).toBeGreaterThan(LOW_LATENCY_MAX_TARGET_DELAY_MS);
  });

  it("keeps a 5000 ms jitter window so a spike persists at 3.5s and clears after 5s", () => {
    const pacer = new FramePacer<number>();
    // Frame 0 establishes fastest=5ms; frames 1..40 inject a 30ms jitter burst (40 frames = >10% of 210).
    pacer.onArrival(0, 5);
    for (let i = 1; i <= 40; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 35);
    }
    expect(pacer.targetDelayMs).toBeGreaterThan(20);

    // At 3.5s (frame 210): outside 2.5s low-latency window, but STILL inside 0.4.1's 5000 ms window.
    for (let i = 41; i <= 210; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    expect(pacer.targetDelayMs).toBeGreaterThan(20);

    // Past 5000 ms after the burst (frame 360 = 6.0s), all burst frames have expired.
    for (let i = 211; i <= 360; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    expect(pacer.targetDelayMs).toBe(0);
  });

  it("treats notifyTouch() as a no-op when 'pacer' is OFF", () => {
    const pacer = new FramePacer<number>();
    for (let i = 0; i < 40; i++) {
      const ts = i * REFRESH;
      const at = ts + 5 + (i % 2 === 0 ? REFRESH : 0);
      pacer.onArrival(ts, at);
    }
    const baseTarget = pacer.targetDelayMs;
    expect(baseTarget).toBeGreaterThanOrEqual(14);
    pacer.notifyTouch(40 * REFRESH + 5);
    expect(pacer.targetDelayMs).toBe(baseTarget);
  });

  it("does not unlatch a 1-refresh-behind queue when 'pacer' is OFF", () => {
    const pacer = new FramePacer<number>();
    // Establish a clean 0ms-jitter link.
    for (let i = 0; i < 10; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    // Push 2 frames and hold them persistently 0.75 * REFRESH behind live across 6 ticks.
    pacer.push(0, 100, 105);
    pacer.push(1, 100 + REFRESH, 105 + REFRESH);
    let skipped = 0;
    for (let k = 0; k < 6; k++) {
      const baseTs = 100 + k * REFRESH;
      const now = baseTs + REFRESH + 5 + REFRESH * 0.75;
      pacer.onArrival(baseTs + 2 * REFRESH, now);
      pacer.push(k + 2, baseTs + 2 * REFRESH, now);
      pacer.next(now, () => skipped++);
    }
    expect(skipped).toBe(0);
  });

  it("continues where it stopped after a stall and catches up at 0.4.1 rate", () => {
    const frames = steady(300, () => 5).map((f) => (f.ts > 2000 && f.ts < 2300 ? { ts: f.ts, at: 2300 } : f));
    const { drawn } = play(frames, 5100, false);
    const steps = drawn.slice(1).map(([ts], i) => ts - drawn[i]![0]);
    expect(Math.max(...steps)).toBeLessThan(4.5 * REFRESH);
    const late = drawn.filter(([ts]) => ts > 3500).map(([ts, at]) => at - ts);
    expect(Math.max(...late)).toBeLessThan(MAX_TARGET_DELAY_MS + 3 * REFRESH);
  });

  it("starts over when the phone's clock jumps", () => {
    const pacer = new FramePacer<string>();
    pacer.onArrival(500_000, 10);
    pacer.push("old", 500_000, 10);
    expect(pacer.next(20, () => {})).toBe("old");
    pacer.onArrival(3, 30);
    pacer.push("new", 3, 30);
    expect(pacer.next(37, () => {})).toBe("new");
  });

  it("grows its internal ring queue cleanly past initial capacity while preserving FIFO order", () => {
    const pacer = new FramePacer<number>();
    for (let i = 0; i < 80; i++) {
      pacer.onArrival(i * REFRESH, i * REFRESH + 5);
      pacer.push(i, i * REFRESH, i * REFRESH + 5);
    }
    expect(pacer.depth).toBe(80);
    const dropped: number[] = [];
    pacer.drop(2, (f) => dropped.push(f));
    expect(dropped).toHaveLength(78);
    expect(dropped[0]).toBe(0);
    expect(dropped[77]).toBe(77);
    expect(pacer.depth).toBe(2);
    expect(pacer.next(78 * REFRESH + 5, () => {})).toBe(78);
    expect(pacer.next(79 * REFRESH + 5, () => {})).toBe(79);
  });
});

describe("FramePacer ('pacer' ON / lowLatency=true)", () => {
  it("caps target delay at 36 ms", () => {
    const { pacer } = play(steady(300, (i) => (i % 5 === 0 ? 250 : 0)), 5000, true);
    expect(pacer.targetDelayMs).toBeLessThanOrEqual(LOW_LATENCY_MAX_TARGET_DELAY_MS);
    expect(pacer.targetDelayMs).toBe(LOW_LATENCY_MAX_TARGET_DELAY_MS);
  });

  it("biases target delay to 0ms during touch on clean links while preserving cushion on jittery Wi-Fi", () => {
    // Clean/low-jitter link (10 ms jitter <= 12 ms threshold): touch boost drops target to 0 ms for 500 ms.
    const clean = new FramePacer<number>({ lowLatency: true });
    for (let i = 0; i < 40; i++) {
      const ts = i * REFRESH;
      const at = ts + 5 + (i % 2 === 0 ? 10 : 0);
      clean.onArrival(ts, at);
    }
    expect(clean.targetDelayMs).toBeGreaterThanOrEqual(9);
    expect(clean.targetDelayMs).toBeLessThanOrEqual(12);

    const touchAt = 40 * REFRESH + 5;
    clean.notifyTouch(touchAt);
    expect(clean.targetDelayMs).toBe(0);

    clean.onArrival(41 * REFRESH, touchAt + 200);
    expect(clean.targetDelayMs).toBe(0);

    clean.onArrival(80 * REFRESH, touchAt + 600);
    expect(clean.targetDelayMs).toBeGreaterThan(0);

    // Jittery 2.4 GHz hotspot link (36 ms target > 12 ms threshold): sustained panning must preserve
    // the measured jitter cushion instead of clamping to 0 ms and dropping frames via catch_up.
    const hotspot = new FramePacer<number>({ lowLatency: true });
    for (let i = 0; i < 60; i++) {
      const ts = i * REFRESH;
      const at = ts + 5 + (i % 5 === 0 ? 50 : 0);
      hotspot.onArrival(ts, at);
    }
    expect(hotspot.targetDelayMs).toBe(LOW_LATENCY_MAX_TARGET_DELAY_MS);
    hotspot.notifyTouch(60 * REFRESH + 5);
    expect(hotspot.targetDelayMs).toBe(LOW_LATENCY_MAX_TARGET_DELAY_MS);
  });

  it("recovers quickly (2.5s window) back to 0ms target delay after a transient jitter spike", () => {
    const pacer = new FramePacer<number>({ lowLatency: true });
    for (let i = 0; i < 30; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5 + (i % 3 === 0 ? 30 : 0));
    }
    expect(pacer.targetDelayMs).toBeGreaterThan(10);

    for (let i = 30; i < 210; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    expect(pacer.targetDelayMs).toBe(0);
  });

  it("catches up faster than 0.4.1 on a large 350ms stall via the convex catch-up curve", () => {
    const legacy = new FramePacer<number>({ lowLatency: false });
    const fast = new FramePacer<number>({ lowLatency: true });

    // Anchor both pacers with a normal frame at late=5, then simulate a 350ms stall (late=355).
    legacy.onArrival(0, 5);
    legacy.push(0, 0, 5);
    legacy.next(5, () => {});

    fast.onArrival(0, 5);
    fast.push(0, 0, 5);
    fast.next(5, () => {});

    // Stall frame arrives 350ms late while queue is empty -> offset becomes 355ms.
    legacy.onArrival(100, 455);
    legacy.push(1, 100, 455);
    fast.onArrival(100, 455);
    fast.push(1, 100, 455);

    // Advance 100ms of slewing: legacy runs at max 0.8x (~80ms), lowLatency runs near 1.8x (~180ms).
    legacy.next(555, () => {});
    fast.next(555, () => {});
    expect(fast.delayMs).toBeLessThan(legacy.delayMs - 50);
  });

  it("unlatches a persistently 1-refresh-behind queue on a clean link after 4 refreshes", () => {
    const pacer = new FramePacer<number>({ lowLatency: true });
    for (let i = 0; i < 10; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    pacer.push(0, 100, 105);
    pacer.push(1, 100 + REFRESH, 105 + REFRESH);
    let skipped = 0;
    for (let k = 0; k < 6; k++) {
      const baseTs = 100 + k * REFRESH;
      const now = baseTs + REFRESH + 5 + REFRESH * 0.75;
      pacer.onArrival(baseTs + 2 * REFRESH, now);
      pacer.push(k + 2, baseTs + 2 * REFRESH, now);
      pacer.next(now, () => skipped++);
    }
    expect(skipped).toBeGreaterThanOrEqual(1);
  });

  it("toggles cleanly at runtime via setLowLatency(true/false)", () => {
    const pacer = new FramePacer<number>();
    for (let i = 0; i < 60; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5 + (i % 5 === 0 ? 250 : 0));
    }
    expect(pacer.targetDelayMs).toBe(MAX_TARGET_DELAY_MS);

    // Turn ON -> cap drops immediately to 36 ms; jittery link preserves cushion even on touch.
    pacer.setLowLatency(true);
    expect(pacer.targetDelayMs).toBe(LOW_LATENCY_MAX_TARGET_DELAY_MS);
    pacer.notifyTouch(60 * REFRESH + 5);
    expect(pacer.targetDelayMs).toBe(LOW_LATENCY_MAX_TARGET_DELAY_MS);

    // Turn OFF -> cap restores to 50 ms immediately.
    pacer.setLowLatency(false);
    expect(pacer.targetDelayMs).toBe(MAX_TARGET_DELAY_MS);
  });

  it("re-anchors cleanly when setLowLatency(true) expires all arrivals under a large clock offset", () => {
    for (const [videoTsMs, startNow] of [
      [1_000_000, 5_000],
      [5_000, 1_000_000]
    ] as const) {
      const pacer = new FramePacer<number>();
      pacer.onArrival(videoTsMs, startNow);
      pacer.push(1, videoTsMs, startNow);
      expect(pacer.next(startNow, () => {})).toBe(1);

      // Advance >2.5s idle so lastNow moves past the low-latency 2500ms jitter window.
      const afterIdle = startNow + 3_000;
      expect(pacer.next(afterIdle, () => {})).toBeNull();

      // Turning low-latency ON expires all buffered arrivals; offset must clear rather than slew toward 0.
      pacer.setLowLatency(true);
      expect(pacer.delayMs).toBe(0);

      // Even if a decoded frame is pushed before the next arrival, offset re-anchors cleanly.
      pacer.push(2, videoTsMs + 3_000, afterIdle);
      expect(pacer.delayMs).toBe(0);
      expect(pacer.next(afterIdle + 16, () => {})).toBe(2);

      // Next arrival + push anchors normal delay tracking with zero corruption.
      pacer.onArrival(videoTsMs + 3_032, afterIdle + 32);
      pacer.push(3, videoTsMs + 3_032, afterIdle + 32);
      expect(pacer.delayMs).toBeLessThan(1);
      expect(pacer.next(afterIdle + 32, () => {})).toBe(3);
    }
  });

  it("keeps monotonic min-deque strictly consistent when RING_CAP (512) force-evicts samples above 102 fps", () => {
    const pacer = new FramePacer<number>();
    // Frame 0 arrives with late=0; frames 1..511 arrive within 2000ms (~256 fps) with late=20.
    pacer.onArrival(0, 0);
    for (let i = 1; i < 512; i++) {
      const now = i * 4; // 250 fps -> all 512 samples stay inside the 5000ms window
      pacer.onArrival(now - 20, now);
    }
    // Frame 0 (late=0) is still in the 512-entry ring -> fastest=0, p90(late)=20 -> targetDelayMs=20.
    expect(pacer.targetDelayMs).toBe(20);

    // 513th sample force-evicts frame 0 from both arrival ring and min-deque -> all surviving lates are 20.
    const now512 = 512 * 4;
    pacer.onArrival(now512 - 20, now512);
    expect(pacer.targetDelayMs).toBe(0);
  });

  it("drops target delay to 0ms immediately after an RTT step-up rolls out of the window", () => {
    const pacer = new FramePacer<number>({ lowLatency: true });
    pacer.onArrival(0, 5);
    for (let i = 1; i <= 240; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 25);
    }
    expect(pacer.targetDelayMs).toBe(0);

    for (let i = 241; i <= 480; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 200);
    }
    expect(pacer.targetDelayMs).toBe(0);
  });

  it("tracks exact p90(late) - fastest immediately on an RTT step-down", () => {
    const pacer = new FramePacer<number>({ lowLatency: true });
    for (let i = 0; i < 120; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 35);
    }
    expect(pacer.targetDelayMs).toBe(0);

    for (let i = 120; i < 135; i++) {
      const ts = i * REFRESH;
      pacer.onArrival(ts, ts + 5);
    }
    expect(pacer.targetDelayMs).toBe(30);
  });
});

describe("replay of a car-like link", () => {
  afterEach(() => vi.unstubAllGlobals());

  const createPipeline =
    (flags: readonly PageFlag[] = []) =>
    (canvas: HTMLCanvasElement, onRequestIdr: () => void) => {
      const video = new VideoPipeline(canvas, { onRequestIdr });
      if (flags.length > 0) video.setFlags(new Set(flags));
      return video;
    };

  // Exact 0.4.1 default (all flags OFF):
  it.each([1, 2, 3])("draws almost every frame with all flags OFF (seed %i)", (seed) => {
    const result = replay(
      carLikeSchedule(157, seed),
      createPipeline(),
      (name, value) => vi.stubGlobal(name, value)
    );
    expect(result.notDrawnPercent).toBeLessThan(5);
    expect(result.pauses).toBeLessThan(110);
    expect(result.keyframeRequests).toBe(0);
    expect(result.delayP50).toBeLessThan(70);
  });

  // With pacer + burst_drain ON:
  it.each([1, 2, 3])("draws almost every frame with pacer + burst_drain ON (seed %i)", (seed) => {
    const result = replay(
      carLikeSchedule(157, seed),
      createPipeline(["pacer", "burst_drain"]),
      (name, value) => vi.stubGlobal(name, value)
    );
    expect(result.notDrawnPercent).toBeLessThan(5);
    expect(result.pauses).toBeLessThan(110);
    expect(result.keyframeRequests).toBe(0);
    expect(result.delayP50).toBeLessThan(70);
  });

  // Seen in the car on 2026-12-26: after a stall of 9 to 10 s the page drew nothing until it reconnected.
  const stalls = [2_000, 9_000, 10_500].flatMap((stall) => [0, 20, 40, 80, 150].map((pause) => [stall, pause] as const));
  it.each(stalls)("draws again after a stall of %i ms and %i ms more before live video (0.4.1 default)", (stall, pause) => {
    const held = 60;
    const back = 5000 + stall;
    const frames: ReplayFrame[] = [];
    for (let i = 0; i < 1500; i++) {
      const ts = i * REFRESH;
      if (ts < 5000) frames.push({ ts, at: ts + 5 });
      else if (ts < 5000 + held * REFRESH) frames.push({ ts, at: back + (i % held) * 0.2 });
      else if (ts > back + 12 + pause) frames.push({ ts, at: ts + 5 });
    }
    frames.sort((a, b) => a.at - b.at || a.ts - b.ts);
    const result = replay(
      frames,
      createPipeline(),
      (name, value) => vi.stubGlobal(name, value)
    );
    expect(result.lastDrawnTs).toBeGreaterThan(frames.at(-1)!.ts - 100);
    expect(result.keyframeRequests).toBe(0);
    expect(result.drawn).toBeGreaterThan(frames.length - held - 40);
  });
});
