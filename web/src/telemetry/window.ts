export interface WindowSummary {
  readonly p50: number;
  readonly p95: number;
  readonly max: number;
}

/** Durations in ms since the last report. */
export class DurationWindow {
  private values: number[] = [];

  constructor(private readonly capacity = 1000) {}

  add(ms: number): void {
    if (this.values.length < this.capacity) this.values.push(ms);
  }

  /** Returns null if nothing was added, and starts again. */
  take(): WindowSummary | null {
    if (this.values.length === 0) return null;
    const sorted = this.values.sort((a, b) => a - b);
    this.values = [];
    const at = (share: number) => Math.round(sorted[Math.max(0, Math.ceil(sorted.length * share) - 1)]! * 10) / 10;
    return { p50: at(0.5), p95: at(0.95), max: at(1) };
  }
}
