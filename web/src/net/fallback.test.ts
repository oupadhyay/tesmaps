import { describe, expect, it } from "vitest";
import { LinkWatch, STALL_MS, TransportChooser } from "./fallback.ts";

/** Runs the watch once a second and returns the first stall as "second: reason". */
function run(seconds: number, each: (watch: LinkWatch, now: number, second: number) => void): string | null {
  const watch = new LinkWatch(0);
  for (let s = 1; s <= seconds; s++) {
    each(watch, s * 1000, s);
    const stall = watch.check(s * 1000);
    if (stall) return `${s}: ${stall}`;
  }
  return null;
}

describe("LinkWatch", () => {
  it("accepts a still picture for as long as the phone answers", () => {
    expect(run(600, (w, now, s) => {
      if (s === 1) { w.onVideoData(now); w.onVideoFrame(9); }
      if (s % 2 === 0) { w.onData(now); w.onPong(9, now); }
    })).toBeNull();
  });

  it("reports a silent link", () => {
    expect(run(60, (w, now, s) => { if (s <= 10) w.onData(now); })).toBe("15: went silent");
  });

  it("reports missing video although the phone answers", () => {
    expect(run(60, (w, now, s) => {
      if (s <= 10) { w.onVideoData(now); w.onVideoFrame(s); }
      if (s % 2 === 0) { w.onData(now); w.onPong(s, now); }
    })).toBe("17: video stopped arriving");
  });

  it("reports video that never started, but not a phone without video", () => {
    const pong = (seq?: number) => run(60, (w, now) => { w.onData(now); w.onPong(seq, now); });
    expect(pong(3)).toBe("6: video stopped arriving");
    expect(pong(undefined)).toBeNull();
  });

  it("does not call a slow frame a stall", () => {
    expect(run(60, (w, now) => { w.onVideoData(now); w.onPong(5, now); })).toBeNull();
  });

  it("ignores the time a page was suspended", () => {
    const watch = new LinkWatch(0);
    expect(watch.check(60_000)).toBeNull();
    for (let t = 61_000; t < 60_000 + STALL_MS; t += 1000) expect(watch.check(t)).toBeNull();
    expect(watch.check(60_000 + STALL_MS)).toBe("went silent");
  });
});

describe("TransportChooser", () => {
  it("moves to TCP after a UDP failure and stays there", () => {
    const chooser = new TransportChooser(() => true);
    expect(chooser.next("wt")).toBe("wt");
    expect(chooser.onFailed("wt", "stalled")).toBe(true);
    expect(chooser.next("wt")).toBe("ws");
    expect(chooser.next(null)).toBe("ws");
    expect(chooser.fallbackReason).toBe("stalled");
    chooser.reset();
    expect(chooser.next("wt")).toBe("wt");
  });

  it("alternates while neither connects", () => {
    const chooser = new TransportChooser(() => true);
    const tried = [0, 1, 2, 3].map(() => {
      const mode = chooser.next("wt");
      chooser.onFailed(mode, "timeout");
      return mode;
    });
    expect(tried).toEqual(["wt", "ws", "wt", "ws"]);
  });

  it("obeys a TCP selection, and never leaves UDP on a page the phone does not serve", () => {
    const phone = new TransportChooser(() => true);
    expect(phone.next("ws")).toBe("ws");
    expect(phone.onFailed("ws", "timeout")).toBe(false);
    expect(phone.next("ws")).toBe("ws");
    const other = new TransportChooser(() => true);
    expect(other.next(null)).toBe("wt");
    expect(other.onFailed("wt", "timeout")).toBe(false);
    expect(other.next(null)).toBe("wt");
  });

  it("uses TCP when the browser has no WebTransport", () => {
    const chooser = new TransportChooser(() => false);
    expect(chooser.next("wt")).toBe("ws");
    expect(chooser.onFailed("ws", "timeout")).toBe(false);
    expect(chooser.next("wt")).toBe("ws");
  });
});
