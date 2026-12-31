import { describe, expect, it } from "vitest";
import { DEAD_MS, GRACE_MS, LinkWatch, SILENT_MS, STALL_MS, TCP_STALL_MS, TransportChooser } from "./fallback.ts";

const TICK_MS = 250;

/** Runs the watch four times a second (outage mode) and returns the first stall as "second: reason". */
function runOutage(seconds: number, each: (watch: LinkWatch, now: number) => void): string | null {
  const watch = new LinkWatch(0);
  for (let now = TICK_MS; now <= seconds * 1000; now += TICK_MS) {
    each(watch, now);
    const stall = watch.check(now);
    if (stall) return `${now / 1000}: ${stall}`;
  }
  return null;
}

/** Runs the watch once a second with an explicit 0.4.1 giveUpMs (`STALL_MS` UDP or `TCP_STALL_MS` TCP). */
function runLegacy(
  seconds: number,
  giveUpMs: number,
  each: (watch: LinkWatch, now: number, second: number) => void
): string | null {
  const watch = new LinkWatch(0, giveUpMs);
  for (let s = 1; s <= seconds; s++) {
    each(watch, s * 1000, s);
    const stall = watch.check(s * 1000);
    if (stall) return `${s}: ${stall}`;
  }
  return null;
}

describe("LinkWatch", () => {
  it("accepts a still picture for as long as the phone answers", () => {
    expect(
      runOutage(600, (w, now) => {
        if (now === TICK_MS) {
          w.onVideoData(now);
          w.onVideoFrame(9);
        }
        if (now % 500 === 0) {
          w.onData(now);
          w.onPong(9, now);
        }
        w.onPhoneAnswered(now);
      })
    ).toBeNull();
  });

  it("matches exact 0.4.1 silence timeouts (5s UDP, 8s TCP) when outage is off", () => {
    expect(
      runLegacy(60, STALL_MS, (w, now, s) => {
        if (s <= 10) w.onData(now);
      })
    ).toBe("15: went silent");

    expect(
      runLegacy(60, TCP_STALL_MS, (w, now, s) => {
        if (s <= 10) w.onData(now);
      })
    ).toBe("18: went silent");
  });

  it("asks for a sign of life only while nothing arrives", () => {
    const watch = new LinkWatch(0);
    watch.onData(1000);
    expect([1250, 1500, 2500].map((now) => [watch.isQuiet(now), watch.isSilent(now)])).toEqual([
      [false, false],
      [true, false],
      [true, true]
    ]);
  });

  it("keeps the connection in an outage until the phone has given it up (20s)", () => {
    expect(
      runOutage(60, (w, now) => {
        if (now <= 10_000) w.onData(now);
      })
    ).toBe(`${10 + DEAD_MS / 1000}: went silent`);
  });

  it("keeps the connection when the stream comes back together with the phone", () => {
    expect(
      runOutage(60, (w, now) => {
        if (now <= 10_000 || now >= 16_000) w.onData(now);
        if (now >= 15_750) w.onPhoneAnswered(now);
      })
    ).toBeNull();
  });

  it("gives up a silent connection soon after the phone answered elsewhere", () => {
    const at = 10_000 + SILENT_MS;
    const stall = runOutage(60, (w, now) => {
      if (now <= 10_000) w.onData(now);
      else w.onPhoneAnswered(now);
    });
    expect(stall).toBe(`${(at + Math.ceil(GRACE_MS / TICK_MS) * TICK_MS) / 1000}: went silent`);
  });

  it("reports missing video although the phone answers", () => {
    expect(
      runOutage(60, (w, now) => {
        if (now <= 10_000) {
          w.onVideoData(now);
          w.onVideoFrame(now / 1000);
        }
        if (now % 2000 === 0) {
          w.onData(now);
          w.onPong(now / 1000, now);
        }
      })
    ).toBe(`${12 + STALL_MS / 1000}: video stopped arriving`);
  });

  it("reports video that never started, but not a phone without video", () => {
    const pong = (seq?: number) =>
      runOutage(60, (w, now) => {
        w.onData(now);
        w.onPong(seq, now);
      });
    expect(pong(3)).toBe("5.25: video stopped arriving");
    expect(pong(undefined)).toBeNull();
  });

  it("does not call a slow frame a stall", () => {
    expect(
      runOutage(60, (w, now) => {
        w.onVideoData(now);
        w.onPong(5, now);
      })
    ).toBeNull();
  });

  it("ignores the time a page was suspended", () => {
    const watch = new LinkWatch(0);
    expect(watch.check(60_000)).toBeNull();
    expect(watch.isSilent(60_000 + SILENT_MS - 1)).toBe(false);
    for (let t = 60_000 + TICK_MS; t < 60_000 + DEAD_MS; t += TICK_MS) expect(watch.check(t)).toBeNull();
    expect(watch.check(60_000 + DEAD_MS)).toBe("went silent");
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

  it("tries UDP once more after silence, and moves to TCP if that connection goes silent too", () => {
    const chooser = new TransportChooser(() => true);
    chooser.next("wt");
    chooser.onConnected(0);
    chooser.onSilent("wt", "went silent", 100_000);
    expect(chooser.next("wt")).toBe("wt");
    chooser.onConnected(101_000);
    chooser.onSilent("wt", "went silent", 110_000);
    expect(chooser.next("wt")).toBe("ws");
    expect(chooser.fallbackReason).toBe("went silent");
  });

  it("stays on UDP through outages that are far apart", () => {
    const chooser = new TransportChooser(() => true);
    for (let outage = 0; outage < 5; outage++) {
      expect(chooser.next("wt")).toBe("wt");
      chooser.onConnected(outage * 60_000);
      chooser.onSilent("wt", "went silent", outage * 60_000 + 50_000);
    }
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
