import { DurationWindow, type WindowSummary } from "../telemetry/window.ts";

/** A picture that stands still this long while the source moved counts as a freeze. */
export const FREEZE_MS = 200;
/** Some of the time that the source itself was still may be missing because of rounding and pacing. */
const STILL_TOLERANCE_MS = 100;

/**
 * Measures what the person in the car sees. Android Auto sends no frames for a still picture, so a gap counts as a
 * freeze only if the source's timestamps do not explain it.
 */
export class SmoothnessMeter {
  private readonly gaps = new DurationWindow();
  private lastArrivalAt: number | null = null;
  private last: { seq: number; ts: number } | null = null;
  private lastDrawAt: number | null = null;
  /** Times that the source stood still, for frames not drawn yet. */
  private stills: { until: number; ms: number }[] = [];
  private freezeCount = 0;

  get freezes(): number {
    return this.freezeCount;
  }

  onArrival(seq: number, tsMs: number, now: number): void {
    if (this.lastArrivalAt !== null) this.gaps.add(now - this.lastArrivalAt);
    this.lastArrivalAt = now;
    // After a lost frame, nobody knows whether the source stood still.
    if (this.last !== null && seq === ((this.last.seq + 1) & 0xffff)) {
      const ms = tsMs - this.last.ts;
      if (ms > FREEZE_MS / 2) this.stills.push({ until: tsMs, ms });
    }
    this.last = { seq, ts: tsMs };
  }

  onDraw(tsMs: number, now: number): void {
    let still = 0;
    if (this.stills.length > 0) {
      let write = 0;
      for (let i = 0; i < this.stills.length; i++) {
        const s = this.stills[i]!;
        if (s.until > tsMs) {
          this.stills[write++] = s;
        } else if (s.ms > still) {
          still = s.ms;
        }
      }
      this.stills.length = write;
    }
    if (this.lastDrawAt !== null) {
      const gap = now - this.lastDrawAt;
      if (gap > FREEZE_MS && gap - still > STILL_TOLERANCE_MS) this.freezeCount++;
    }
    this.lastDrawAt = now;
  }

  /** Times between two arriving frames since the last call. Contains the times that the source stood still. */
  takeGaps(): WindowSummary | null {
    return this.gaps.take();
  }

  /** The connection starts again. The time without one is not a freeze. */
  reset(): void {
    this.lastArrivalAt = null;
    this.last = null;
    this.lastDrawAt = null;
    this.stills = [];
  }
}
