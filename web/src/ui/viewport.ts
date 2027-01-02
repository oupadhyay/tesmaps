import type { Viewport } from "../protocol/wire.ts";

/** A new shape restarts Android Auto's video, so wait until the driver has stopped dragging the window. */
const SETTLE_MS = 700;

/** Reports the room for the picture whenever the car's browser window changes its size. */
export class ViewportWatch {
  private timer: ReturnType<typeof setTimeout> | null = null;
  private last: Viewport | null = null;

  constructor(
    private readonly element: { readonly clientWidth: number; readonly clientHeight: number },
    /** True while the on-screen keyboard can take room away for a moment. */
    private readonly isTyping: () => boolean,
    private readonly onChange: () => void,
    private readonly getDpr?: () => number
  ) {}

  /** For the message that is sent on every connection. */
  take(): Viewport | undefined {
    const size = this.measure();
    if (size) this.last = size;
    return this.last ?? undefined;
  }

  onResize(): void {
    if (this.timer !== null) clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.timer = null;
      const size = this.measure();
      if (this.isTyping()) return this.onResize();
      if (
        size &&
        (size.width !== this.last?.width || size.height !== this.last?.height || size.dpr !== this.last?.dpr)
      ) {
        this.onChange();
      }
    }, SETTLE_MS);
  }

  /** Null while the page has no size, for example in a hidden window. */
  private measure(): Viewport | null {
    const { clientWidth: width, clientHeight: height } = this.element;
    if (width < 100 || height < 100) return null;
    const rawDpr = this.getDpr?.();
    if (typeof rawDpr === "number" && Number.isFinite(rawDpr) && rawDpr >= 0.5 && rawDpr <= 6) {
      return { width, height, dpr: Math.round(rawDpr * 1000) / 1000 };
    }
    return { width, height };
  }
}
