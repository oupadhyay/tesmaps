/** Translates DOM PointerEvents on the video surface into normalized multi-touch packets with minimal latency. */

import {
  MAX_TOUCH_POINTERS,
  TOUCH_ACTION_CANCEL,
  TOUCH_ACTION_DOWN,
  TOUCH_ACTION_MOVE,
  TOUCH_ACTION_PDOWN,
  TOUCH_ACTION_PUP,
  TOUCH_ACTION_UP,
  type TouchAction,
  type TouchPointer
} from "../protocol/wire.ts";
import { DurationWindow } from "../telemetry/window.ts";
import type { DisplayRect } from "../video/decoder.ts";

interface ActiveTouch {
  readonly domPointerId: number;
  readonly slotId: number;
  xNorm: number;
  yNorm: number;
  clientX: number;
  clientY: number;
}

export interface TouchControllerOptions {
  readonly surface: HTMLElement;
  readonly overlay: HTMLElement;
  readonly getDisplayRect: () => DisplayRect;
  readonly onSendTouch: (
    action: TouchAction,
    actionIndex: number,
    pointers: readonly TouchPointer[],
    reliable?: boolean
  ) => void;
  readonly onUserActivity?: () => void;
  /**
   * Dispatch MOVE immediately on leading edge with 6 ms throttle (`"touch"` PageFlag).
   * Defaults to `() => false` (exact 0.4.1 `requestAnimationFrame` coalescing).
   */
  readonly immediateMove?: () => boolean;
}

/**
 * Leading-edge throttle interval for MOVE events.
 * 60Hz–125Hz touch digitizers (>=8ms spacing) dispatch immediately with 0ms rAF wait;
 * ultra-dense >166Hz mouse/stylus bursts coalesce cleanly onto the next animation frame.
 */
const MIN_MOVE_INTERVAL_MS = 6;

function clamp01(v: number): number {
  if (!Number.isFinite(v)) return 0;
  return v < 0 ? 0 : v > 1 ? 1 : v;
}

export class TouchController {
  private readonly surface: HTMLElement;
  private readonly overlay: HTMLElement;
  private readonly getDisplayRect: () => DisplayRect;
  private readonly onSendTouch: TouchControllerOptions["onSendTouch"];
  private readonly onUserActivity?: () => void;

  private readonly active = new Map<number, ActiveTouch>();
  /** Fixed 5-slot table indexed by slotId (0..4) so active pointers are always naturally sorted. */
  private readonly slots: (ActiveTouch | null)[] = new Array<ActiveTouch | null>(MAX_TOUCH_POINTERS).fill(null);
  private readonly dotElements = new Map<number, HTMLDivElement>();
  private cachedRect: DisplayRect | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private windowListenersBound = false;

  private moveDirty = false;
  private moveRafId: number | null = null;
  private immediateMoveFn: () => boolean;
  private lastMoveSentAt = Number.NEGATIVE_INFINITY;
  private showDots = false;
  private eventsSent = 0;
  /** From the browser's touch event until it is handed to the network. */
  readonly sendDelays = new DurationWindow();
  private oldestEventAt: number | null = null;

  private readonly onViewportInvalidated = () => {
    this.cachedRect = null;
  };

  private readonly onPointerDown = (ev: PointerEvent) => {
    if (ev.pointerType === "mouse" && ev.button !== 0) return;
    if (this.active.size >= MAX_TOUCH_POINTERS && !this.active.has(ev.pointerId)) {
      return;
    }

    ev.preventDefault();
    this.onUserActivity?.();
    this.oldestEventAt ??= ev.timeStamp;

    try {
      this.surface.setPointerCapture(ev.pointerId);
    } catch {
      // Ignore synthetic events without active pointer capture
    }

    // Flush any coalesced move strictly on the reliable control stream so it cannot reorder past PDOWN.
    this.flushPendingMove(true);

    const existing = this.active.get(ev.pointerId);
    let entry: ActiveTouch;
    if (existing) {
      entry = existing;
    } else {
      const slotId = this.allocateSlot();
      entry = {
        domPointerId: ev.pointerId,
        slotId,
        xNorm: 0,
        yNorm: 0,
        clientX: ev.clientX,
        clientY: ev.clientY
      };
      this.slots[slotId] = entry;
      this.active.set(ev.pointerId, entry);
    }
    this.updateCoords(entry, ev.clientX, ev.clientY);

    const action: TouchAction = this.active.size > 1 ? TOUCH_ACTION_PDOWN : TOUCH_ACTION_DOWN;
    this.emitSlots(action, ev.pointerId, true);
    this.renderDots();
  };

  private readonly onPointerMove = (ev: PointerEvent) => {
    const entry = this.active.get(ev.pointerId);
    if (!entry) return;
    ev.preventDefault();
    const now = performance.now();
    this.oldestEventAt ??= ev.timeStamp;

    this.updateCoords(entry, ev.clientX, ev.clientY);

    if (this.immediateMoveFn() && now - this.lastMoveSentAt >= MIN_MOVE_INTERVAL_MS) {
      this.cancelMoveRaf();
      this.moveDirty = false;
      this.lastMoveSentAt = now;
      this.emitSlots(TOUCH_ACTION_MOVE, -1);
    } else {
      this.moveDirty = true;
      if (this.moveRafId === null) {
        this.moveRafId = window.requestAnimationFrame(() => {
          this.moveRafId = null;
          this.flushPendingMove();
        });
      }
    }
    this.renderDots();
  };

  private readonly onPointerUp = (ev: PointerEvent) => {
    const entry = this.active.get(ev.pointerId);
    if (!entry) return;
    ev.preventDefault();
    this.oldestEventAt ??= ev.timeStamp;

    this.updateCoords(entry, ev.clientX, ev.clientY);
    if (this.immediateMoveFn()) {
      // With `"touch"` ON, cancel any queued move so UP/PUP carries the final coordinates reliably
      // and never races with an unreliable datagram MOVE on a separate QUIC channel.
      this.cancelMoveRaf();
      this.moveDirty = false;
    } else {
      // With `"touch"` OFF (0.4.1), flush any queued move reliably before lifting.
      this.flushPendingMove(true);
    }

    const action: TouchAction = this.active.size > 1 ? TOUCH_ACTION_PUP : TOUCH_ACTION_UP;
    this.emitSlots(action, ev.pointerId, true);

    this.slots[entry.slotId] = null;
    this.active.delete(ev.pointerId);
    if (this.active.size === 0) {
      this.lastMoveSentAt = Number.NEGATIVE_INFINITY;
    }
    this.renderDots();
  };

  private readonly onPointerCancel = (ev: PointerEvent) => {
    // Ignore lostpointercapture for pointers that already lifted in onPointerUp (e.g., lifting finger 1 of a pinch).
    if (!this.active.has(ev.pointerId)) return;
    ev.preventDefault();
    this.cancelMoveRaf();
    this.moveDirty = false;
    this.emitSlots(TOUCH_ACTION_CANCEL, -1, true);
    this.active.clear();
    this.slots.fill(null);
    this.lastMoveSentAt = Number.NEGATIVE_INFINITY;
    this.renderDots();
  };

  constructor(options: TouchControllerOptions) {
    this.surface = options.surface;
    this.overlay = options.overlay;
    this.getDisplayRect = options.getDisplayRect;
    this.onSendTouch = options.onSendTouch;
    this.onUserActivity = options.onUserActivity;
    this.immediateMoveFn = options.immediateMove ?? (() => false);

    this.surface.addEventListener("pointerdown", this.onPointerDown);
    this.surface.addEventListener("pointermove", this.onPointerMove);
    this.surface.addEventListener("pointerup", this.onPointerUp);
    this.surface.addEventListener("pointercancel", this.onPointerCancel);
    this.surface.addEventListener("lostpointercapture", this.onPointerCancel);

    if (
      typeof ResizeObserver !== "undefined" &&
      typeof Element !== "undefined" &&
      this.surface instanceof Element
    ) {
      this.resizeObserver = new ResizeObserver(this.onViewportInvalidated);
      this.resizeObserver.observe(this.surface);
    }
    if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
      window.addEventListener("resize", this.onViewportInvalidated, { passive: true });
      window.addEventListener("scroll", this.onViewportInvalidated, { passive: true });
      this.windowListenersBound = true;
    }
  }

  /** Toggle leading-edge immediate MOVE dispatch (`"touch"` PageFlag) at runtime. */
  setImmediateMove(enabled: boolean): void {
    this.immediateMoveFn = () => enabled;
  }

  /** Invalidates the cached surface display rect (call when video aspect ratio or layout changes). */
  invalidateDisplayRect(): void {
    this.cachedRect = null;
  }

  setShowDots(enabled: boolean): void {
    this.showDots = enabled;
    this.overlay.hidden = !enabled;
    this.renderDots();
  }

  getEventsSent(): number {
    return this.eventsSent;
  }

  destroy(): void {
    this.cancelMoveRaf();
    this.resizeObserver?.disconnect();
    this.resizeObserver = null;
    if (this.windowListenersBound) {
      window.removeEventListener("resize", this.onViewportInvalidated);
      window.removeEventListener("scroll", this.onViewportInvalidated);
      this.windowListenersBound = false;
    }
    this.surface.removeEventListener("pointerdown", this.onPointerDown);
    this.surface.removeEventListener("pointermove", this.onPointerMove);
    this.surface.removeEventListener("pointerup", this.onPointerUp);
    this.surface.removeEventListener("pointercancel", this.onPointerCancel);
    this.surface.removeEventListener("lostpointercapture", this.onPointerCancel);
    this.active.clear();
    this.slots.fill(null);
    this.cachedRect = null;
    this.clearDotElements();
  }

  private allocateSlot(): number {
    for (let s = 0; s < MAX_TOUCH_POINTERS; s++) {
      if (this.slots[s] === null) {
        return s;
      }
    }
    return 0;
  }

  private resolveDisplayRect(): DisplayRect {
    let rect = this.cachedRect;
    if (rect === null) {
      rect = this.getDisplayRect();
      if (rect.width > 0 && rect.height > 0) {
        this.cachedRect = rect;
      }
    }
    return rect;
  }

  private updateCoords(entry: ActiveTouch, clientX: number, clientY: number): void {
    const rect = this.resolveDisplayRect();
    const w = rect.width > 1 ? rect.width : 1;
    const h = rect.height > 1 ? rect.height : 1;
    const x = clamp01((clientX - rect.left) / w);
    const y = clamp01((clientY - rect.top) / h);
    entry.xNorm = Math.round(x * 65535);
    entry.yNorm = Math.round(y * 65535);
    entry.clientX = clientX;
    entry.clientY = clientY;
  }

  private flushPendingMove(reliable = false): void {
    this.cancelMoveRaf();
    if (!this.moveDirty || this.active.size === 0) {
      this.moveDirty = false;
      return;
    }
    this.moveDirty = false;
    this.lastMoveSentAt = performance.now();
    this.emitSlots(TOUCH_ACTION_MOVE, -1, reliable);
  }

  private cancelMoveRaf(): void {
    if (this.moveRafId !== null) {
      window.cancelAnimationFrame(this.moveRafId);
      this.moveRafId = null;
    }
  }

  /**
   * Emits all active pointers in ascending slotId order in a single pass over the 5-slot array,
   * avoiding Array.from / sort / map allocations on every touch event.
   */
  private emitSlots(action: TouchAction, targetDomPointerId: number, reliable = false): void {
    const count = this.active.size;
    if (count === 0) return;
    const wirePointers: TouchPointer[] = new Array<TouchPointer>(count);
    let idx = 0;
    let actionIndex = 0;
    for (let s = 0; s < MAX_TOUCH_POINTERS; s++) {
      const p = this.slots[s];
      if (!p) continue;
      if (p.domPointerId === targetDomPointerId) {
        actionIndex = idx;
      }
      wirePointers[idx++] = {
        pointerId: p.slotId,
        xNorm: p.xNorm,
        yNorm: p.yNorm
      };
    }
    if (idx === 0) return;
    this.eventsSent++;
    this.onSendTouch(action, actionIndex, wirePointers, reliable);
    if (this.oldestEventAt !== null) this.sendDelays.add(performance.now() - this.oldestEventAt);
    this.oldestEventAt = null;
  }

  private renderDots(): void {
    if (!this.showDots) {
      if (this.dotElements.size > 0) this.clearDotElements();
      return;
    }
    for (let s = 0; s < MAX_TOUCH_POINTERS; s++) {
      const p = this.slots[s];
      let el = this.dotElements.get(s);
      if (!p) {
        if (el) {
          el.remove();
          this.dotElements.delete(s);
        }
        continue;
      }
      if (!el) {
        el = document.createElement("div");
        el.className = "touch-dot";
        this.overlay.appendChild(el);
        this.dotElements.set(s, el);
      }
      el.style.transform = `translate3d(${Math.round(p.clientX)}px, ${Math.round(p.clientY)}px, 0)`;
    }
  }

  private clearDotElements(): void {
    for (const el of this.dotElements.values()) {
      el.remove();
    }
    this.dotElements.clear();
  }
}
