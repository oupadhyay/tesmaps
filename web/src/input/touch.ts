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

/** Two moves for each picture of a 60 Hz screen are enough, however fast the screen reports the finger. */
const MOVE_INTERVAL_MS = 8;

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
    pointers: readonly TouchPointer[]
  ) => void;
  readonly onUserActivity?: () => void;
  /** Send a movement when it happens, at most every 8 ms. Otherwise once for each refresh of the screen, as 0.4.1 did. */
  readonly sendsAtOnce?: () => boolean;
}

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
  private readonly usedSlots = new Set<number>();
  private readonly dotElements = new Map<number, HTMLDivElement>();
  private moveDirty = false;
  private moveTimer: ReturnType<typeof setTimeout> | null = null;
  private moveRafId: number | null = null;
  private readonly sendsAtOnce: () => boolean;
  private lastMoveSentAt = Number.NEGATIVE_INFINITY;
  /** Where the picture was when the first finger came down. Reading it for every move would force a layout. */
  private displayRect: DisplayRect | null = null;
  private showDots = false;
  private eventsSent = 0;
  /** From the browser's touch event until it is handed to the network. */
  readonly sendDelays = new DurationWindow();
  private oldestEventAt: number | null = null;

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

    this.flushPendingMove();

    if (this.active.size === 0) this.displayRect = null;
    const slotId = this.allocateSlot();
    const coords = this.normalize(ev.clientX, ev.clientY);
    this.active.set(ev.pointerId, {
      domPointerId: ev.pointerId,
      slotId,
      xNorm: coords.xNorm,
      yNorm: coords.yNorm,
      clientX: ev.clientX,
      clientY: ev.clientY
    });

    const list = this.orderedPointers();
    const actionIndex = list.findIndex((p) => p.domPointerId === ev.pointerId);
    const action: TouchAction = list.length > 1 ? TOUCH_ACTION_PDOWN : TOUCH_ACTION_DOWN;
    this.emit(action, Math.max(0, actionIndex), list);
    this.renderDots();
  };

  private readonly onPointerMove = (ev: PointerEvent) => {
    const entry = this.active.get(ev.pointerId);
    if (!entry) return;
    const atOnce = this.sendsAtOnce();
    if (!atOnce && ev.type === "pointerrawupdate") return;
    ev.preventDefault();
    // The same movement comes twice: at once as a raw update, and as a move just before the next refresh.
    if (ev.clientX === entry.clientX && ev.clientY === entry.clientY) return;
    this.oldestEventAt ??= ev.timeStamp;

    const coords = this.normalize(ev.clientX, ev.clientY);
    entry.xNorm = coords.xNorm;
    entry.yNorm = coords.yNorm;
    entry.clientX = ev.clientX;
    entry.clientY = ev.clientY;

    this.moveDirty = true;
    if (!atOnce) {
      this.moveRafId ??= requestAnimationFrame(() => this.flushPendingMove());
      return this.renderDots();
    }
    const waitMs = this.lastMoveSentAt + MOVE_INTERVAL_MS - performance.now();
    if (waitMs <= 0) this.flushPendingMove();
    else this.moveTimer ??= setTimeout(() => this.flushPendingMove(), waitMs);
    this.renderDots();
  };

  private readonly onPointerUp = (ev: PointerEvent) => {
    if (!this.active.has(ev.pointerId)) return;
    ev.preventDefault();
    this.oldestEventAt ??= ev.timeStamp;

    // Update final coordinate and flush any queued move before lifting
    const entry = this.active.get(ev.pointerId)!;
    const coords = this.normalize(ev.clientX, ev.clientY);
    entry.xNorm = coords.xNorm;
    entry.yNorm = coords.yNorm;
    entry.clientX = ev.clientX;
    entry.clientY = ev.clientY;
    this.flushPendingMove();

    const list = this.orderedPointers();
    const actionIndex = list.findIndex((p) => p.domPointerId === ev.pointerId);
    const action: TouchAction = list.length > 1 ? TOUCH_ACTION_PUP : TOUCH_ACTION_UP;
    this.emit(action, Math.max(0, actionIndex), list);

    this.usedSlots.delete(entry.slotId);
    this.active.delete(ev.pointerId);
    this.renderDots();
  };

  private readonly onPointerCancel = (ev: PointerEvent) => {
    if (this.active.size === 0) return;
    ev.preventDefault();
    this.cancelMoveTimer();
    const list = this.orderedPointers();
    this.emit(TOUCH_ACTION_CANCEL, 0, list);
    this.active.clear();
    this.usedSlots.clear();
    this.renderDots();
  };

  constructor(options: TouchControllerOptions) {
    this.surface = options.surface;
    this.overlay = options.overlay;
    this.getDisplayRect = options.getDisplayRect;
    this.onSendTouch = options.onSendTouch;
    this.onUserActivity = options.onUserActivity;
    this.sendsAtOnce = options.sendsAtOnce ?? (() => false);

    this.surface.addEventListener("pointerdown", this.onPointerDown);
    this.surface.addEventListener("pointerrawupdate", this.onPointerMove as EventListener);
    this.surface.addEventListener("pointermove", this.onPointerMove);
    this.surface.addEventListener("pointerup", this.onPointerUp);
    this.surface.addEventListener("pointercancel", this.onPointerCancel);
    this.surface.addEventListener("lostpointercapture", this.onPointerCancel);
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
    this.cancelMoveTimer();
    this.surface.removeEventListener("pointerdown", this.onPointerDown);
    this.surface.removeEventListener("pointerrawupdate", this.onPointerMove as EventListener);
    this.surface.removeEventListener("pointermove", this.onPointerMove);
    this.surface.removeEventListener("pointerup", this.onPointerUp);
    this.surface.removeEventListener("pointercancel", this.onPointerCancel);
    this.surface.removeEventListener("lostpointercapture", this.onPointerCancel);
    this.active.clear();
    this.usedSlots.clear();
    this.clearDotElements();
  }

  private allocateSlot(): number {
    for (let s = 0; s < MAX_TOUCH_POINTERS; s++) {
      if (!this.usedSlots.has(s)) {
        this.usedSlots.add(s);
        return s;
      }
    }
    return 0;
  }

  private normalize(clientX: number, clientY: number): { xNorm: number; yNorm: number } {
    const rect = (this.displayRect ??= this.getDisplayRect());
    const w = Math.max(1, rect.width);
    const h = Math.max(1, rect.height);
    const x = clamp01((clientX - rect.left) / w);
    const y = clamp01((clientY - rect.top) / h);
    return {
      xNorm: Math.round(x * 65535),
      yNorm: Math.round(y * 65535)
    };
  }

  private orderedPointers(): ActiveTouch[] {
    return Array.from(this.active.values()).sort((a, b) => a.slotId - b.slotId);
  }

  private flushPendingMove(): void {
    this.cancelMoveTimer();
    if (!this.moveDirty || this.active.size === 0) {
      this.moveDirty = false;
      return;
    }
    this.moveDirty = false;
    this.lastMoveSentAt = performance.now();
    this.emit(TOUCH_ACTION_MOVE, 0, this.orderedPointers());
  }

  private cancelMoveTimer(): void {
    if (this.moveTimer !== null) clearTimeout(this.moveTimer);
    this.moveTimer = null;
    if (this.moveRafId !== null) cancelAnimationFrame(this.moveRafId);
    this.moveRafId = null;
  }

  private emit(action: TouchAction, actionIndex: number, list: readonly ActiveTouch[]): void {
    if (list.length === 0) return;
    const wirePointers: TouchPointer[] = list.map((p) => ({
      pointerId: p.slotId,
      xNorm: p.xNorm,
      yNorm: p.yNorm
    }));
    this.eventsSent++;
    this.onSendTouch(action, actionIndex, wirePointers);
    if (this.oldestEventAt !== null) this.sendDelays.add(performance.now() - this.oldestEventAt);
    this.oldestEventAt = null;
  }

  private renderDots(): void {
    if (!this.showDots) {
      this.clearDotElements();
      return;
    }
    const activeSlots = new Set<number>();
    for (const p of this.active.values()) {
      activeSlots.add(p.slotId);
      let el = this.dotElements.get(p.slotId);
      if (!el) {
        el = document.createElement("div");
        el.className = "touch-dot";
        this.overlay.appendChild(el);
        this.dotElements.set(p.slotId, el);
      }
      el.style.transform = `translate3d(${Math.round(p.clientX)}px, ${Math.round(p.clientY)}px, 0)`;
    }

    for (const [slotId, el] of this.dotElements.entries()) {
      if (!activeSlots.has(slotId)) {
        el.remove();
        this.dotElements.delete(slotId);
      }
    }
  }

  private clearDotElements(): void {
    for (const el of this.dotElements.values()) {
      el.remove();
    }
    this.dotElements.clear();
  }
}
