import { afterEach, describe, expect, it, vi } from "vitest";
import {
  TOUCH_ACTION_CANCEL,
  TOUCH_ACTION_DOWN,
  TOUCH_ACTION_MOVE,
  TOUCH_ACTION_PDOWN,
  TOUCH_ACTION_PUP,
  TOUCH_ACTION_UP,
  type TouchAction,
  type TouchPointer
} from "../protocol/wire.ts";
import { TouchController } from "./touch.ts";

interface SentTouch {
  action: TouchAction;
  actionIndex: number;
  pointers: readonly TouchPointer[];
  reliable: boolean | undefined;
  at: number;
}

function makeHarness(
  initialRect = { left: 0, top: 0, width: 1280, height: 720 },
  immediateMove?: () => boolean
) {
  let now = 0;
  let nextRafId = 1;
  const rafQueue = new Map<number, () => void>();
  const winListeners = new Map<string, Set<() => void>>();

  vi.stubGlobal("performance", { now: () => now });
  vi.stubGlobal("window", {
    requestAnimationFrame: (cb: () => void) => {
      const id = nextRafId++;
      rafQueue.set(id, cb);
      return id;
    },
    cancelAnimationFrame: (id: number) => {
      rafQueue.delete(id);
    },
    addEventListener: (type: string, fn: () => void) => {
      let set = winListeners.get(type);
      if (!set) {
        set = new Set();
        winListeners.set(type, set);
      }
      set.add(fn);
    },
    removeEventListener: (type: string, fn: () => void) => {
      winListeners.get(type)?.delete(fn);
    }
  });

  const surfaceListeners = new Map<string, (ev: unknown) => void>();
  const surface = {
    addEventListener: (type: string, fn: (ev: unknown) => void) => surfaceListeners.set(type, fn),
    removeEventListener: (type: string) => surfaceListeners.delete(type),
    setPointerCapture: () => {}
  } as unknown as HTMLElement;
  const overlay = { hidden: true } as unknown as HTMLElement;

  let rect = { ...initialRect };
  let rectReads = 0;
  const sent: SentTouch[] = [];
  let activityCount = 0;

  const controller = new TouchController({
    surface,
    overlay,
    getDisplayRect: () => {
      rectReads++;
      return rect;
    },
    onSendTouch: (action, actionIndex, pointers, reliable) => {
      sent.push({ action, actionIndex, pointers, reliable, at: now });
    },
    onUserActivity: () => {
      activityCount++;
    },
    immediateMove
  });

  const fire = (type: string, pointerId: number, x: number, y: number, pointerType = "touch") => {
    surfaceListeners.get(type)?.({
      pointerType,
      button: 0,
      pointerId,
      clientX: x,
      clientY: y,
      timeStamp: now,
      preventDefault: () => {}
    });
  };

  const flushRaf = () => {
    const pending = Array.from(rafQueue.values());
    rafQueue.clear();
    for (const cb of pending) cb();
  };

  return {
    controller,
    sent,
    setNow: (t: number) => {
      now = t;
    },
    setRect: (next: { left: number; top: number; width: number; height: number }) => {
      rect = next;
    },
    getRectReads: () => rectReads,
    getActivityCount: () => activityCount,
    triggerWindowResize: () => {
      for (const fn of winListeners.get("resize") ?? []) fn();
    },
    fire,
    flushRaf,
    pendingRafCount: () => rafQueue.size
  };
}

describe("TouchController (0.4.1 default / 'touch' OFF)", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("coalesces TOUCH_ACTION_MOVE to requestAnimationFrame and flushes reliably before UP (0.4.1 parity)", () => {
    const h = makeHarness();

    h.setNow(10);
    h.fire("pointerdown", 1, 640, 360);
    expect(h.sent).toHaveLength(1);
    expect(h.sent[0]!.action).toBe(TOUCH_ACTION_DOWN);

    // Even with 10 ms spacing (> 6 ms), moves do NOT send immediately when 'touch' is OFF.
    h.setNow(20);
    h.fire("pointermove", 1, 700, 360);
    h.setNow(30);
    h.fire("pointermove", 1, 800, 360);
    expect(h.sent).toHaveLength(1);
    expect(h.pendingRafCount()).toBe(1);

    // rAF flushes the latest coalesced position.
    h.setNow(33);
    h.flushRaf();
    expect(h.sent).toHaveLength(2);
    expect(h.sent[1]!.action).toBe(TOUCH_ACTION_MOVE);
    expect(h.sent[1]!.pointers[0]!.xNorm).toBe(Math.round((800 / 1280) * 65535));

    // A queued move before pointerup flushes reliably right before UP (exact 0.4.1 sequence).
    h.setNow(40);
    h.fire("pointermove", 1, 900, 360);
    expect(h.pendingRafCount()).toBe(1);
    h.setNow(45);
    h.fire("pointerup", 1, 960, 360);
    expect(h.pendingRafCount()).toBe(0);
    expect(h.sent.map((e) => e.action)).toEqual([
      TOUCH_ACTION_DOWN,
      TOUCH_ACTION_MOVE,
      TOUCH_ACTION_MOVE,
      TOUCH_ACTION_UP
    ]);
    expect(h.sent[2]!.reliable).toBe(true);
    expect(h.sent[3]!.reliable).toBe(true);
    expect(h.getRectReads()).toBe(1);
    h.controller.destroy();
  });

  it("caches DisplayRect across gestures and re-reads after invalidation or window resize", () => {
    const h = makeHarness({ left: 0, top: 0, width: 1000, height: 500 });

    h.setNow(1);
    h.fire("pointerdown", 1, 500, 250);
    h.setNow(10);
    h.fire("pointerup", 1, 500, 250);
    expect(h.getRectReads()).toBe(1);

    // Second gesture reuses cached rect.
    h.setNow(100);
    h.fire("pointerdown", 2, 500, 250);
    h.setNow(110);
    h.fire("pointerup", 2, 500, 250);
    expect(h.getRectReads()).toBe(1);

    // Window resize invalidates cache and picks up the new geometry.
    h.setRect({ left: 100, top: 0, width: 800, height: 500 });
    h.triggerWindowResize();
    h.setNow(200);
    h.fire("pointerdown", 3, 500, 250);
    expect(h.getRectReads()).toBe(2);
    expect(h.sent.at(-1)!.pointers[0]!.xNorm).toBe(Math.round(0.5 * 65535));

    // Explicit invalidateDisplayRect() also triggers a fresh read.
    h.controller.invalidateDisplayRect();
    h.setNow(210);
    h.fire("pointerup", 3, 500, 250);
    expect(h.getRectReads()).toBe(3);
    h.controller.destroy();
  });

  it("maintains sorted pointer slot order and accurate actionIndex across multi-touch and cancel", () => {
    const h = makeHarness({ left: 0, top: 0, width: 1000, height: 1000 });

    h.setNow(0);
    h.fire("pointerdown", 10, 100, 100); // slot 0
    h.setNow(10);
    h.fire("pointerdown", 20, 200, 200); // slot 1
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_PDOWN);
    expect(h.sent.at(-1)!.actionIndex).toBe(1);
    expect(h.sent.at(-1)!.pointers.map((p) => p.pointerId)).toEqual([0, 1]);

    // Lift slot 0 -> slot 1 remains active.
    h.setNow(20);
    h.fire("pointerup", 10, 100, 100);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_PUP);
    expect(h.sent.at(-1)!.actionIndex).toBe(0);

    // New pointer reuses slot 0 and must appear BEFORE slot 1 in sorted order!
    h.setNow(30);
    h.fire("pointerdown", 30, 300, 300);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_PDOWN);
    expect(h.sent.at(-1)!.actionIndex).toBe(0);
    expect(h.sent.at(-1)!.pointers.map((p) => p.pointerId)).toEqual([0, 1]);

    // Cancel clears all active pointers and pending move rAF.
    h.setNow(32);
    h.fire("pointercancel", 30, 300, 300);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_CANCEL);
    expect(h.pendingRafCount()).toBe(0);
    h.controller.destroy();
  });

  it("ignores lostpointercapture for an already-lifted pinch finger without cancelling remaining finger", () => {
    const h = makeHarness({ left: 0, top: 0, width: 1000, height: 1000 });

    h.setNow(0);
    h.fire("pointerdown", 10, 200, 200);
    h.setNow(10);
    h.fire("pointerdown", 20, 600, 600);

    // Lift finger 1; browsers fire lostpointercapture(10) immediately afterward.
    h.setNow(20);
    h.fire("pointerup", 10, 200, 200);
    h.setNow(20);
    h.fire("lostpointercapture", 10, 200, 200);

    // Must NOT emit TOUCH_ACTION_CANCEL; finger 2 must remain active and emit MOVE + UP cleanly.
    expect(h.sent.some((e) => e.action === TOUCH_ACTION_CANCEL)).toBe(false);
    h.setNow(30);
    h.fire("pointermove", 20, 700, 700);
    h.flushRaf();
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_MOVE);
    expect(h.sent.at(-1)!.pointers).toHaveLength(1);
    h.setNow(40);
    h.fire("pointerup", 20, 700, 700);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_UP);

    h.controller.destroy();
  });
});

describe("TouchController ('touch' ON / immediateMove)", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("dispatches 125Hz pointermove immediately on the leading edge with zero rAF wait", () => {
    const h = makeHarness(undefined, () => true);

    h.setNow(10);
    h.fire("pointerdown", 1, 640, 360);
    expect(h.sent).toHaveLength(1);
    expect(h.sent[0]!.action).toBe(TOUCH_ACTION_DOWN);
    expect(h.sent[0]!.at).toBe(10);

    // 8ms spacing (125Hz) exceeds MIN_MOVE_INTERVAL_MS (6ms): every move sends immediately.
    for (let step = 1; step <= 5; step++) {
      const t = 10 + step * 8;
      h.setNow(t);
      h.fire("pointermove", 1, 640 + step * 10, 360);
      expect(h.sent).toHaveLength(1 + step);
      expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_MOVE);
      expect(h.sent.at(-1)!.at).toBe(t);
      expect(h.pendingRafCount()).toBe(0);
    }

    h.setNow(60);
    h.fire("pointerup", 1, 690, 360);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_UP);
    expect(h.getRectReads()).toBe(1);
    expect(h.getActivityCount()).toBe(1);
    h.controller.destroy();
  });

  it("coalesces ultra-dense <6ms bursts onto rAF without losing the final position", () => {
    const h = makeHarness(undefined, () => true);

    h.setNow(0);
    h.fire("pointerdown", 1, 0, 0);

    // Leading move at t=2ms sends immediately.
    h.setNow(2);
    h.fire("pointermove", 1, 128, 72);
    expect(h.sent).toHaveLength(2);

    // Sub-6ms burst at t=3, 4, 5ms coalesces into a single rAF flush.
    h.setNow(3);
    h.fire("pointermove", 1, 256, 144);
    h.setNow(4);
    h.fire("pointermove", 1, 384, 216);
    h.setNow(5);
    h.fire("pointermove", 1, 640, 360);
    expect(h.sent).toHaveLength(2);
    expect(h.pendingRafCount()).toBe(1);

    h.setNow(16.67);
    h.flushRaf();
    expect(h.sent).toHaveLength(3);
    expect(h.sent[2]!.action).toBe(TOUCH_ACTION_MOVE);
    expect(h.sent[2]!.pointers[0]!.xNorm).toBe(Math.round(0.5 * 65535));
    expect(h.sent[2]!.pointers[0]!.yNorm).toBe(Math.round(0.5 * 65535));
    h.controller.destroy();
  });

  it("avoids unreliable MOVE race on pointerup and sends pre-PDOWN flushed MOVE reliably", () => {
    const h = makeHarness({ left: 0, top: 0, width: 1000, height: 1000 }, () => true);

    h.setNow(0);
    h.fire("pointerdown", 1, 100, 100);
    h.setNow(2);
    h.fire("pointermove", 1, 200, 200); // leading move sent immediately (unreliable)
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_MOVE);
    expect(h.sent.at(-1)!.reliable).toBe(false);

    // Sub-6ms coalesced move leaves moveDirty=true.
    h.setNow(4);
    h.fire("pointermove", 1, 300, 300);
    expect(h.pendingRafCount()).toBe(1);

    // Second finger down flushes coalesced move with reliable=true right before PDOWN.
    h.setNow(5);
    h.fire("pointerdown", 2, 400, 400);
    expect(h.sent[h.sent.length - 2]!.action).toBe(TOUCH_ACTION_MOVE);
    expect(h.sent[h.sent.length - 2]!.reliable).toBe(true);
    expect(h.sent[h.sent.length - 1]!.action).toBe(TOUCH_ACTION_PDOWN);
    expect(h.sent[h.sent.length - 1]!.reliable).toBe(true);

    // Another coalesced move before pointerup must be cancelled rather than racing ahead of PUP/UP.
    h.setNow(7);
    h.fire("pointermove", 2, 500, 500);
    expect(h.pendingRafCount()).toBe(1);
    const countBeforeUp = h.sent.length;
    h.setNow(8);
    h.fire("pointerup", 2, 550, 550);
    expect(h.sent).toHaveLength(countBeforeUp + 1);
    expect(h.sent.at(-1)!.action).toBe(TOUCH_ACTION_PUP);
    expect(h.sent.at(-1)!.reliable).toBe(true);
    expect(h.sent.at(-1)!.pointers[1]!.xNorm).toBe(Math.round(0.55 * 65535));
    expect(h.pendingRafCount()).toBe(0);

    h.controller.destroy();
  });

  it("toggles cleanly at runtime via setImmediateMove(true/false)", () => {
    const h = makeHarness();

    h.setNow(0);
    h.fire("pointerdown", 1, 100, 100);
    h.setNow(10);
    h.fire("pointermove", 1, 200, 100);
    // Default OFF -> queued in rAF, not sent immediately.
    expect(h.sent).toHaveLength(1);
    h.flushRaf();
    expect(h.sent).toHaveLength(2);

    // Enable live -> next move >=6ms dispatches immediately.
    h.controller.setImmediateMove(true);
    h.setNow(20);
    h.fire("pointermove", 1, 300, 100);
    expect(h.sent).toHaveLength(3);
    expect(h.pendingRafCount()).toBe(0);

    // Disable live -> back to rAF coalescing.
    h.controller.setImmediateMove(false);
    h.setNow(30);
    h.fire("pointermove", 1, 400, 100);
    expect(h.sent).toHaveLength(3);
    expect(h.pendingRafCount()).toBe(1);
    h.flushRaf();
    expect(h.sent).toHaveLength(4);
    h.controller.destroy();
  });
});
