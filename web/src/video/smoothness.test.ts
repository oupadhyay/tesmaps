import { describe, expect, it } from "vitest";
import { SmoothnessMeter } from "./smoothness.ts";

function run(frames: { ts: number; arrives?: number; draws?: number | null; seq?: number; afterHold?: boolean }[]): SmoothnessMeter {
  const meter = new SmoothnessMeter();
  frames.forEach((f, i) => {
    const arrives = f.arrives ?? f.ts + 10;
    meter.onArrival(f.seq ?? i, f.ts, arrives, f.afterHold);
    if (f.draws !== null) meter.onDraw(f.ts, f.draws ?? arrives + 20);
  });
  return meter;
}

describe("SmoothnessMeter", () => {
  it("counts a late frame as a freeze", () => {
    expect(run([{ ts: 0 }, { ts: 17 }, { ts: 33, arrives: 400 }, { ts: 50, arrives: 401 }]).freezes).toBe(1);
  });

  it("does not count a picture that stands still at the source", () => {
    expect(run([{ ts: 0 }, { ts: 17 }, { ts: 3000 }, { ts: 3017 }]).freezes).toBe(0);
    expect(run([{ ts: 0 }, { ts: 3000, arrives: 3060 }]).freezes).toBe(0);
  });

  it("counts a stall that made the source wait too", () => {
    expect(run([{ ts: 0 }, { ts: 17 }, { ts: 900, afterHold: true }, { ts: 917 }]).freezes).toBe(1);
    expect(run([{ ts: 0 }, { ts: 17 }, { ts: 60, afterHold: true }, { ts: 77 }]).freezes).toBe(0);
  });

  it("counts a wait for a keyframe after lost frames", () => {
    expect(run([{ ts: 0, seq: 0 }, { ts: 700, seq: 9 }]).freezes).toBe(1);
    expect(run([{ ts: 0 }, { ts: 17, draws: null }, { ts: 33, draws: null }, { ts: 50, draws: 500 }]).freezes).toBe(1);
  });

  it("reports arrival gaps once and starts again after a new connection", () => {
    const meter = run([{ ts: 0 }, { ts: 17 }, { ts: 117 }]);
    expect(meter.takeGaps()).toEqual({ p50: 17, p95: 100, max: 100 });
    expect(meter.takeGaps()).toBeNull();
    meter.reset();
    meter.onArrival(0, 0, 9000);
    meter.onDraw(0, 9000);
    expect(meter.freezes).toBe(0);
    expect(meter.takeGaps()).toBeNull();
  });

  it("follows the sequence number over its end", () => {
    expect(run([{ ts: 0, seq: 0xffff }, { ts: 3000, seq: 0 }]).freezes).toBe(0);
  });
});
