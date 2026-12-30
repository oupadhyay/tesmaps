import { afterEach, describe, expect, it, vi } from "vitest";
import { VideoPipeline } from "./decoder.ts";
import { FramePacer, MAX_TARGET_DELAY_MS } from "./pacer.ts";
import { carLikeSchedule, replay, type ReplayFrame } from "./replay.ts";

const REFRESH = 1000 / 60;

/** Plays frames that decode at once. Returns [timestamp, draw time] of each drawn frame. */
function play(frames: readonly ReplayFrame[], until: number): { drawn: [number, number][]; skipped: number; pacer: FramePacer<number> } {
  const pacer = new FramePacer<number>();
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

describe("FramePacer", () => {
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

  it("limits the delay it adds", () => {
    const { pacer } = play(steady(300, (i) => (i % 5 === 0 ? 250 : 0)), 5000);
    expect(pacer.targetDelayMs).toBeLessThanOrEqual(MAX_TARGET_DELAY_MS);
  });

  it("continues where it stopped after a stall and then catches up", () => {
    const frames = steady(300, () => 5).map((f) => (f.ts > 2000 && f.ts < 2300 ? { ts: f.ts, at: 2300 } : f));
    const { drawn } = play(frames, 5100);
    const steps = drawn.slice(1).map(([ts], i) => ts - drawn[i]![0]);
    expect(Math.max(...steps)).toBeLessThan(4.5 * REFRESH);
    const late = drawn.filter(([ts]) => ts > 3500).map(([ts, at]) => at - ts);
    expect(Math.max(...late)).toBeLessThan(MAX_TARGET_DELAY_MS + 3 * REFRESH);
  });

  it("keeps a spare frame after pauses, and gives it back when they stop", () => {
    // Every 2 s, all frames of 60 ms arrive together. After 20 s the link is even.
    const frames = steady(3000, () => 5).map((f) => {
      const intoPause = f.at % 2000;
      return f.at < 20_000 && intoPause < 60 ? { ts: f.ts, at: f.at - intoPause + 60 } : f;
    });
    const { drawn } = play(frames, 51_000);
    const delays = (from: number, to: number) => drawn.filter(([, at]) => at > from && at < to).map(([ts, at]) => at - ts);
    const steps = drawn.slice(1).map(([ts], i) => ts - drawn[i]![0]);
    expect(Math.min(...delays(17_000, 17_900))).toBeGreaterThan(5 + REFRESH);
    expect(Math.max(...delays(45_000, 50_000))).toBeLessThan(5 + REFRESH);
    expect(Math.max(...steps)).toBeLessThan(2.5 * REFRESH);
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
});

describe("replay of a car-like link", () => {
  afterEach(() => vi.unstubAllGlobals());

  // The same schedules through the pipeline of 06b44bb: 13.8 to 15.9% not drawn, 145 to 162 pauses over 100 ms,
  // 0 to 8 keyframe requests, 33 ms median delay. The car lost 13.9%.
  it.each([1, 2, 3])("draws almost every frame (seed %i)", (seed) => {
    const result = replay(
      carLikeSchedule(157, seed),
      (canvas, onRequestIdr) => new VideoPipeline(canvas, { onRequestIdr }),
      (name, value) => vi.stubGlobal(name, value)
    );
    expect(result.notDrawnPercent).toBeLessThan(5);
    expect(result.pauses).toBeLessThan(110);
    expect(result.keyframeRequests).toBe(0);
    expect(result.delayP50).toBeLessThan(70);
  });

  // Seen in the car on 2026-12-26: after a stall of 9 to 10 s the page drew nothing until it reconnected.
  const stalls = [2_000, 9_000, 10_500].flatMap((stall) => [0, 20, 40, 80, 150].map((pause) => [stall, pause] as const));
  it.each(stalls)("draws again after a stall of %i ms and %i ms more before live video", (stall, pause) => {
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
      (canvas, onRequestIdr) => new VideoPipeline(canvas, { onRequestIdr }),
      (name, value) => vi.stubGlobal(name, value)
    );
    expect(result.lastDrawnTs).toBeGreaterThan(frames.at(-1)!.ts - 100);
    expect(result.keyframeRequests).toBe(0);
    expect(result.drawn).toBeGreaterThan(frames.length - held - 40);
  });
});
