/**
 * Decides when each decoded frame is drawn from the phone's timestamps instead of uneven arrival times.
 *
 * Uses O(1) ring buffer + O(1) monotonic min-deque + O(1) anchored sliding histogram in all modes (pure CPU win).
 * Behavioral policy defaults to exact 0.4.1 (`lowLatency = false`) and switches to low-latency pacing when the
 * `"pacer"` PageFlag is enabled (`lowLatency = true`).
 */

/** Added delay cap in default 0.4.1 mode (`"pacer"` OFF). */
export const MAX_TARGET_DELAY_MS = 50;
/** Added delay cap when `"pacer"` is ON (`lowLatency = true`). */
export const LOW_LATENCY_MAX_TARGET_DELAY_MS = 36;
/** Sliding jitter window in default 0.4.1 mode (`"pacer"` OFF). */
const LEGACY_JITTER_WINDOW_MS = 5000;
/** Sliding jitter window when `"pacer"` is ON (2.5s recovers 2x faster after transient spikes). */
const LOW_LATENCY_JITTER_WINDOW_MS = 2500;
const JITTER_PERCENTILE = 0.9;
/** Ring capacity (power of two; 512 covers >8s at 60 fps, covering both 2.5s and 5s windows). */
const RING_CAP = 512;
const RING_MASK = RING_CAP - 1;
/** Monotonic min-deque capacity (> RING_CAP so head===tail is unambiguously empty even at 512 live samples). */
const MIN_CAP = RING_CAP * 2;
const MIN_MASK = MIN_CAP - 1;
/**
 * Anchored 1ms histogram of raw `late` relative to `histOrigin`.
 * Keeping `histOrigin <= fastest <= histOrigin + HIST_REBASE_DRIFT_MS` guarantees that
 * `fastest + MAX_TARGET_DELAY_MS <= histOrigin + 178 < HIST_OVERFLOW_BIN (255)`,
 * so p90(late) - fastest is exact under arbitrary RTT step-ups, step-downs, and spikes.
 */
const HIST_BINS = 256;
const HIST_OVERFLOW_BIN = HIST_BINS - 1;
const HIST_HEADROOM_MS = 8;
const HIST_REBASE_DRIFT_MS = 128;
/**
 * While touching the screen with `"pacer"` ON on a clean/low-jitter link (`target <= 12 ms`),
 * bias target buffer delay to 0 ms for instant visual response. On jittery 2.4 GHz hotspot links
 * (`target > 12 ms`), preserve the measured jitter cushion so sustained panning never drops frames.
 */
const TOUCH_BOOST_MS = 500;
const TOUCH_BOOST_MAX_JITTER_MS = 12;
/** The phone's clock restarted, or the link stopped for so long that catching up makes no sense. */
const RESYNC_MS = 1500;
/** Exact 0.4.1 catch-up curve (`"pacer"` OFF): 15% to 80% faster, saturating at 100 ms behind. */
const LEGACY_CATCH_UP_MIN = 0.15;
const LEGACY_CATCH_UP_MAX = 0.8;
const LEGACY_CATCH_UP_FULL_AT_MS = 100;
/**
 * Low-latency convex catch-up curve (`"pacer"` ON): gentle (10%) for small deficits <=40ms so natural source frame
 * skips absorb delay without dropping frames, crisp (up to 80%) for 40..120ms Wi-Fi pauses, and rapid (up to 2.2x)
 * for major stalls.
 */
const CATCH_UP_GENTLE = 0.1;
const CATCH_UP_GENTLE_END_MS = 40;
const CATCH_UP_CRISP_MAX = 0.8;
const CATCH_UP_CRISP_END_MS = 120;
const CATCH_UP_STALL_MAX = 2.2;
const CATCH_UP_STALL_SPAN_MS = 300;
/** Growing the buffer slows playback by this much. */
const SLOW_DOWN = 0.05;
const DEFAULT_REFRESH_MS = 1000 / 60;
const INITIAL_QUEUE_CAP = 32;
/** Consecutive overdue refreshes required to unlatch a 1-frame-behind queue on a clean/low-jitter link (`"pacer"` ON). */
const UNLATCH_STREAK = 4;

export interface FramePacerOptions {
  /** Enable low-latency pacing (`"pacer"` PageFlag). Defaults to `false` (exact 0.4.1 behavior). */
  readonly lowLatency?: boolean;
}

export class FramePacer<T> {
  /** Zero-allocation ring buffer storing queued frames and their media timestamps (ms). */
  private qFrames: (T | undefined)[] = new Array<T | undefined>(INITIAL_QUEUE_CAP);
  private qTs = new Float64Array(INITIAL_QUEUE_CAP);
  private qHead = 0;
  private qSize = 0;
  private qMask = INITIAL_QUEUE_CAP - 1;

  /**
   * O(1) arrival window ring storing raw `late` and its current anchored histogram bin.
   * Because bins are relative to a stable `histOrigin` (not a moving `fastest`),
   * `quantile(late_i - fastest) === quantile(late_i) - fastest` remains exact when `fastest` shifts.
   */
  private readonly arrTimes = new Float64Array(RING_CAP);
  private readonly arrLates = new Float64Array(RING_CAP);
  private readonly arrBins = new Uint8Array(RING_CAP);
  private arrHead = 0;
  private arrSize = 0;
  private readonly hist = new Int16Array(HIST_BINS);
  private histOrigin = 0;

  /** O(1) monotonic deque of (arrivalNow, arrivalNow - ts, arrRingSlot) for exact sliding-window minimum. */
  private readonly minTimes = new Float64Array(MIN_CAP);
  private readonly minLates = new Float64Array(MIN_CAP);
  private readonly minSlots = new Uint16Array(MIN_CAP);
  private minHead = 0;
  private minTail = 0;

  private lowLatency: boolean;
  private hasLast = false;
  private lastLate = 0;
  private fastest = 0;

  /** Local draw time minus timestamp. */
  private offset: number | null = null;
  /** The offset that this link needs: its fastest delivery plus the usual jitter. */
  private wanted = 0;
  private target = 0;
  private lastSlewAt = 0;
  private lastRefreshAt = 0;
  private refreshMs = DEFAULT_REFRESH_MS;
  private overdueStreak = 0;
  private lastTouchAt = Number.NEGATIVE_INFINITY;
  private lastNow = 0;

  constructor(options?: FramePacerOptions) {
    this.lowLatency = options?.lowLatency ?? false;
  }

  get isLowLatency(): boolean {
    return this.lowLatency;
  }

  /** Toggle low-latency pacing policy cleanly at runtime when `transport.json` flags change. */
  setLowLatency(enabled: boolean): void {
    if (this.lowLatency === enabled) return;
    this.lowLatency = enabled;
    this.overdueStreak = 0;
    if (!enabled) {
      this.lastTouchAt = Number.NEGATIVE_INFINITY;
    }
    if (this.arrSize === 0) return;

    const cutoff = this.lastNow - this.jitterWindowMs();
    const arrTimes = this.arrTimes;
    const arrBins = this.arrBins;
    const hist = this.hist;
    while (this.arrSize > 0 && arrTimes[this.arrHead]! < cutoff) {
      hist[arrBins[this.arrHead]!]!--;
      this.arrHead = (this.arrHead + 1) & RING_MASK;
      this.arrSize--;
    }

    const minTimes = this.minTimes;
    let mHead = this.minHead;
    const mTail = this.minTail;
    while (mHead !== mTail && minTimes[mHead]! < cutoff) {
      mHead = (mHead + 1) & MIN_MASK;
    }
    this.minHead = mHead;

    if (this.arrSize === 0 || mHead === mTail) {
      this.arrHead = 0;
      this.arrSize = 0;
      this.minHead = 0;
      this.minTail = 0;
      this.hist.fill(0);
      this.hasLast = false;
      this.fastest = 0;
      this.target = 0;
      this.wanted = 0;
      this.offset = null;
      return;
    }

    this.fastest = this.minLates[mHead]!;
    if (this.fastest < this.histOrigin || this.fastest - this.histOrigin > HIST_REBASE_DRIFT_MS) {
      this.rebaseHistogram(Math.floor(this.fastest) - HIST_HEADROOM_MS);
    }
    this.target = this.computeTargetDelay(this.fastest);
    this.wanted = this.fastest + this.effectiveTarget(this.lastNow);
  }

  get depth(): number {
    return this.qSize;
  }

  /** Delay kept on purpose to hide uneven arrivals. */
  get targetDelayMs(): number {
    return this.effectiveTarget(this.lastNow);
  }

  /** How far playback is behind the least delay this link allows. */
  get delayMs(): number {
    if (this.offset === null || !this.hasLast) return 0;
    const activeTarget = this.effectiveTarget(this.lastNow);
    return Math.max(0, this.offset - this.wanted + activeTarget);
  }

  /** Signals recent touch input so the pacer temporarily biases buffer delay toward 0ms (only when `"pacer"` is ON). */
  notifyTouch(now = performance.now()): void {
    if (!this.lowLatency) return;
    this.lastTouchAt = now;
    if (now > this.lastNow) this.lastNow = now;
    if (this.hasLast) {
      this.wanted = this.fastest + this.effectiveTarget(now);
    }
  }

  /** Call for each frame as it arrives, before decoding. O(1) amortized, zero allocations. */
  onArrival(ts: number, now: number): void {
    const late = now - ts;
    this.lastNow = now;

    if (this.hasLast && Math.abs(late - this.lastLate) > RESYNC_MS) {
      this.arrHead = 0;
      this.arrSize = 0;
      this.minHead = 0;
      this.minTail = 0;
      this.hist.fill(0);
      this.target = 0;
      this.offset = null;
      this.overdueStreak = 0;
      this.hasLast = false;
    }

    this.hasLast = true;
    this.lastLate = late;

    const cutoff = now - this.jitterWindowMs();
    const arrTimes = this.arrTimes;
    const arrLates = this.arrLates;
    const arrBins = this.arrBins;
    const hist = this.hist;

    // Evict expired samples from the arrival ring and anchored 1ms histogram.
    while (this.arrSize > 0 && arrTimes[this.arrHead]! < cutoff) {
      hist[arrBins[this.arrHead]!]!--;
      this.arrHead = (this.arrHead + 1) & RING_MASK;
      this.arrSize--;
    }

    // Update sliding-window minimum via monotonic deque.
    const minTimes = this.minTimes;
    const minLates = this.minLates;
    const minSlots = this.minSlots;
    let mHead = this.minHead;
    let mTail = this.minTail;
    while (mHead !== mTail && minTimes[mHead]! < cutoff) {
      mHead = (mHead + 1) & MIN_MASK;
    }

    // If arrival ring is still full (e.g. >102 fps inside a 5s window), force-evict its oldest slot
    // from both the arrival ring and the monotonic min-deque before computing fastest.
    if (this.arrSize === RING_CAP) {
      const evictedSlot = this.arrHead;
      hist[arrBins[evictedSlot]!]!--;
      this.arrHead = (evictedSlot + 1) & RING_MASK;
      this.arrSize--;
      if (mHead !== mTail && minSlots[mHead] === evictedSlot) {
        mHead = (mHead + 1) & MIN_MASK;
      }
    }

    const tail = (this.arrHead + this.arrSize) & RING_MASK;
    while (mHead !== mTail && minLates[(mTail - 1) & MIN_MASK]! >= late) {
      mTail = (mTail - 1) & MIN_MASK;
    }
    minTimes[mTail] = now;
    minLates[mTail] = late;
    minSlots[mTail] = tail;
    this.minHead = mHead;
    this.minTail = (mTail + 1) & MIN_MASK;

    const fastest = minLates[mHead]!;
    this.fastest = fastest;

    // Keep histOrigin <= fastest <= histOrigin + HIST_REBASE_DRIFT_MS; rare rebase on large RTT shifts.
    if (this.arrSize === 0) {
      this.histOrigin = Math.floor(fastest) - HIST_HEADROOM_MS;
    } else if (fastest < this.histOrigin || fastest - this.histOrigin > HIST_REBASE_DRIFT_MS) {
      this.rebaseHistogram(Math.floor(fastest) - HIST_HEADROOM_MS);
    }

    // Insert quantized raw `late` offset from `histOrigin`.
    const rel = late - this.histOrigin;
    const bin =
      rel <= 0
        ? 0
        : rel >= HIST_OVERFLOW_BIN
          ? HIST_OVERFLOW_BIN
          : Math.floor(rel + 0.5);

    arrTimes[tail] = now;
    arrLates[tail] = late;
    arrBins[tail] = bin;
    hist[bin]!++;
    this.arrSize++;

    this.target = this.computeTargetDelay(fastest);
    this.wanted = fastest + this.effectiveTarget(now);
  }

  push(frame: T, ts: number, now: number): void {
    this.lastNow = now;
    this.slew(now);
    if (this.offset === null) {
      this.offset = this.hasLast ? Math.max(this.wanted, now - ts) : now - ts;
    } else if (this.qSize === 0 && now - ts > this.offset) {
      // Playback ran dry. Continue from this frame and catch up from there, so that the picture does not jump.
      this.offset = now - ts;
    }
    if (this.qSize === this.qFrames.length) {
      this.growQueue();
    }
    const tail = (this.qHead + this.qSize) & this.qMask;
    this.qFrames[tail] = frame;
    this.qTs[tail] = ts;
    this.qSize++;
  }

  /** The frame to draw at this display refresh, or null. Frames that lost their turn go to [skip]. */
  next(now: number, skip: (frame: T) => void): T | null {
    this.lastNow = now;
    const sinceRefresh = now - this.lastRefreshAt;
    this.lastRefreshAt = now;
    if (sinceRefresh > 4 && sinceRefresh < 40) this.refreshMs += (sinceRefresh - this.refreshMs) * 0.05;
    this.slew(now);
    if (this.qSize === 0) {
      this.overdueStreak = 0;
      return null;
    }

    const oldestTs = this.qTs[this.qHead]!;
    // The clock jumped while pictures were waiting. Start again from the first one: decoding goes on only when
    // pictures leave this queue, so waiting for a new one to set the clock could wait forever.
    if (this.offset === null || oldestTs + this.offset - now > RESYNC_MS) this.offset = now - oldestTs;

    // Two frames due at once are drawn on two refreshes. Only when a third one is due does the first lose its turn.
    while (
      this.qSize > 1 &&
      now - this.qTs[(this.qHead + 1) & this.qMask]! - this.offset > this.refreshMs
    ) {
      const skipped = this.qFrames[this.qHead]!;
      this.qFrames[this.qHead] = undefined;
      this.qHead = (this.qHead + 1) & this.qMask;
      this.qSize--;
      this.overdueStreak = 0;
      skip(skipped);
    }

    // With `"pacer"` ON, unlatch on a clean or touch-boosted link if the queue stays persistently 1 refresh behind live.
    if (
      this.lowLatency &&
      this.effectiveTarget(now) < 5 &&
      this.qSize > 1 &&
      now - this.qTs[(this.qHead + 1) & this.qMask]! - this.offset > this.refreshMs * 0.5
    ) {
      this.overdueStreak++;
      if (this.overdueStreak >= UNLATCH_STREAK) {
        const skipped = this.qFrames[this.qHead]!;
        this.qFrames[this.qHead] = undefined;
        this.qHead = (this.qHead + 1) & this.qMask;
        this.qSize--;
        this.overdueStreak = 0;
        skip(skipped);
      }
    } else {
      this.overdueStreak = 0;
    }

    if (this.qSize === 0 || now - this.qTs[this.qHead]! - this.offset < -this.refreshMs * 0.5) {
      return null;
    }
    const frame = this.qFrames[this.qHead]!;
    this.qFrames[this.qHead] = undefined;
    this.qHead = (this.qHead + 1) & this.qMask;
    this.qSize--;
    return frame;
  }

  /**
   * Empties the queue except for the newest [keep] frames.
   * When [reanchor] is true (default in low-latency mode or explicit burst drain), clears `offset` so the kept
   * newest frame re-anchors cleanly without waiting behind discarded media time.
   */
  drop(keep: number, skip: (frame: T) => void, reanchor = this.lowLatency): void {
    let dropped = false;
    while (this.qSize > keep) {
      const frame = this.qFrames[this.qHead]!;
      this.qFrames[this.qHead] = undefined;
      this.qHead = (this.qHead + 1) & this.qMask;
      this.qSize--;
      dropped = true;
      skip(frame);
    }
    if (dropped && reanchor) {
      this.offset = null;
      this.overdueStreak = 0;
    }
  }

  reset(): void {
    for (let i = 0; i < this.qSize; i++) {
      this.qFrames[(this.qHead + i) & this.qMask] = undefined;
    }
    this.qHead = 0;
    this.qSize = 0;
    this.arrHead = 0;
    this.arrSize = 0;
    this.minHead = 0;
    this.minTail = 0;
    this.hist.fill(0);
    this.histOrigin = 0;
    this.hasLast = false;
    this.lastLate = 0;
    this.fastest = 0;
    this.offset = null;
    this.wanted = 0;
    this.target = 0;
    this.overdueStreak = 0;
    this.lastTouchAt = Number.NEGATIVE_INFINITY;
    this.lastNow = 0;
  }

  private jitterWindowMs(): number {
    return this.lowLatency ? LOW_LATENCY_JITTER_WINDOW_MS : LEGACY_JITTER_WINDOW_MS;
  }

  private maxTargetDelayMs(): number {
    return this.lowLatency ? LOW_LATENCY_MAX_TARGET_DELAY_MS : MAX_TARGET_DELAY_MS;
  }

  /** Scan at most maxTargetDelay bins starting from fastest's rounded bin (exact sliding p90). */
  private computeTargetDelay(fastest: number): number {
    const maxCap = this.maxTargetDelayMs();
    const startBin = Math.floor(fastest - this.histOrigin + 0.5);
    const maxScanBin = Math.min(HIST_OVERFLOW_BIN, startBin + maxCap - 1);
    const rank = ((this.arrSize - 1) * JITTER_PERCENTILE) | 0;
    const hist = this.hist;
    let cum = 0;
    for (let b = startBin; b <= maxScanBin; b++) {
      cum += hist[b]!;
      if (cum > rank) {
        return b - startBin;
      }
    }
    return maxCap;
  }

  private rebaseHistogram(newOrigin: number): void {
    this.histOrigin = newOrigin;
    const hist = this.hist;
    hist.fill(0);
    const arrLates = this.arrLates;
    const arrBins = this.arrBins;
    const size = this.arrSize;
    let idx = this.arrHead;
    for (let i = 0; i < size; i++) {
      const rel = arrLates[idx]! - newOrigin;
      const bin =
        rel <= 0
          ? 0
          : rel >= HIST_OVERFLOW_BIN
            ? HIST_OVERFLOW_BIN
            : Math.floor(rel + 0.5);
      arrBins[idx] = bin;
      hist[bin]!++;
      idx = (idx + 1) & RING_MASK;
    }
  }

  private effectiveTarget(now: number): number {
    if (!this.lowLatency) return this.target;
    if (this.target <= TOUCH_BOOST_MAX_JITTER_MS && now - this.lastTouchAt < TOUCH_BOOST_MS) {
      return 0;
    }
    return this.target;
  }

  private growQueue(): void {
    const oldCap = this.qFrames.length;
    const newCap = oldCap * 2;
    const nextFrames = new Array<T | undefined>(newCap);
    const nextTs = new Float64Array(newCap);
    for (let i = 0; i < this.qSize; i++) {
      const idx = (this.qHead + i) & this.qMask;
      nextFrames[i] = this.qFrames[idx];
      nextTs[i] = this.qTs[idx]!;
    }
    this.qFrames = nextFrames;
    this.qTs = nextTs;
    this.qHead = 0;
    this.qMask = newCap - 1;
  }

  private slew(now: number): void {
    const elapsed = now - this.lastSlewAt;
    this.lastSlewAt = now;
    if (this.lowLatency && this.hasLast) {
      this.wanted = this.fastest + this.effectiveTarget(now);
    }
    if (this.offset === null || !this.hasLast || elapsed <= 0) return;
    const behind = this.offset - this.wanted;
    if (behind > 0) {
      let speed: number;
      if (this.lowLatency) {
        if (behind <= CATCH_UP_GENTLE_END_MS) {
          speed = CATCH_UP_GENTLE;
        } else if (behind <= CATCH_UP_CRISP_END_MS) {
          const frac = (behind - CATCH_UP_GENTLE_END_MS) / (CATCH_UP_CRISP_END_MS - CATCH_UP_GENTLE_END_MS);
          speed = CATCH_UP_GENTLE + frac * (CATCH_UP_CRISP_MAX - CATCH_UP_GENTLE);
        } else {
          const frac = Math.min(1, (behind - CATCH_UP_CRISP_END_MS) / CATCH_UP_STALL_SPAN_MS);
          speed = CATCH_UP_CRISP_MAX + frac * (CATCH_UP_STALL_MAX - CATCH_UP_CRISP_MAX);
        }
      } else {
        speed = Math.max(
          LEGACY_CATCH_UP_MIN,
          Math.min(1, behind / LEGACY_CATCH_UP_FULL_AT_MS) * LEGACY_CATCH_UP_MAX
        );
      }
      this.offset -= Math.min(behind, elapsed * speed);
    } else {
      this.offset += Math.min(-behind, elapsed * SLOW_DOWN);
    }
  }
}
