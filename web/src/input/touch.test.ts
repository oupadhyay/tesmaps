import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { TouchController } from "./touch.ts";

type Listener = (event: unknown) => void;

function setup(sendsAtOnce = true) {
  const listeners = new Map<string, Listener>();
  const surface = { addEventListener: (type: string, run: Listener) => listeners.set(type, run), setPointerCapture: () => {} };
  const sent: { action: number; x: number; at: number }[] = [];
  let rectReads = 0;
  const touch = new TouchController({
    surface: surface as unknown as HTMLElement,
    overlay: {} as HTMLElement,
    getDisplayRect: () => {
      rectReads++;
      return { left: 0, top: 0, width: 65_535, height: 65_535 };
    },
    onSendTouch: (action, _index, pointers) => sent.push({ action, x: pointers[0]!.xNorm, at: performance.now() }),
    sendsAtOnce: () => sendsAtOnce
  });
  const fire = (type: string, x: number) =>
    listeners.get(type)!({ type, pointerId: 1, pointerType: "touch", clientX: x, clientY: 0, timeStamp: performance.now(), preventDefault: () => {} });
  return { touch, fire, sent, rectReads: () => rectReads };
}

describe("TouchController", () => {
  beforeEach(() => void vi.useFakeTimers({ now: 1000 }));
  afterEach(() => void vi.useRealTimers());

  it("sends the first move at once, and the same movement only once", () => {
    const { fire, sent } = setup();
    fire("pointerdown", 10);
    fire("pointerrawupdate", 20);
    fire("pointermove", 20);
    expect(sent.map((s) => [s.action, s.x])).toEqual([[0, 10], [2, 20]]);
    expect(sent[1]!.at).toBe(sent[0]!.at);
  });

  it("sends at most one move in 8 ms, and always the last position", () => {
    const { fire, sent, rectReads } = setup();
    fire("pointerdown", 0);
    for (let ms = 1; ms <= 100; ms++) {
      vi.advanceTimersByTime(1);
      fire("pointerrawupdate", ms);
    }
    vi.advanceTimersByTime(20);
    const moves = sent.filter((s) => s.action === 2);
    expect(moves.length).toBeLessThanOrEqual(14);
    expect(moves.slice(1).every((m, i) => m.at - moves[i]!.at >= 8)).toBe(true);
    expect(moves.at(-1)!.x).toBe(100);
    expect(rectReads()).toBe(1);
  });

  it("sends the last move before the finger goes up, and none after it", () => {
    const { fire, sent } = setup();
    fire("pointerdown", 0);
    fire("pointerrawupdate", 5);
    fire("pointerrawupdate", 6);
    fire("pointerup", 7);
    vi.advanceTimersByTime(50);
    expect(sent.map((s) => [s.action, s.x])).toEqual([[0, 0], [2, 5], [2, 7], [1, 7]]);
  });

  it("without the flag, sends only the last position of each refresh", () => {
    let refresh: (() => void) | null = null;
    vi.stubGlobal("requestAnimationFrame", (run: () => void) => ((refresh = run), 1));
    vi.stubGlobal("cancelAnimationFrame", () => (refresh = null));
    const { fire, sent } = setup(false);
    fire("pointerdown", 0);
    fire("pointerrawupdate", 5);
    expect(refresh).toBeNull();
    fire("pointermove", 6);
    fire("pointermove", 7);
    vi.advanceTimersByTime(50);
    expect(sent).toHaveLength(1);
    refresh!();
    expect(sent.map((s) => [s.action, s.x])).toEqual([[0, 0], [2, 7]]);
    fire("pointermove", 8);
    refresh!();
    expect(sent.at(-1)!.x).toBe(8);
    vi.unstubAllGlobals();
  });
});
