/** Decides when each decoded frame is drawn, from the phone's timestamps instead of the uneven arrival times. */

/** Added delay never exceeds this, however uneven the link is. Longer stalls show as a pause, then a catch-up. */
export const MAX_TARGET_DELAY_MS = 36;
/** Sliding window for jitter and fastest delivery (2.5s recovers 2x faster after transient spikes than 5s). */
const JITTER_WINDOW_MS = 2500;
const JITTER_PERCENTILE = 0.9;
/** Ring capacity (power of two; 512 covers >8s at 60 fps). */
const RING_CAP = 512;
const RING_MASK = RING_CAP - 1;
/**
 * Anchored 1ms histogram of raw `late` relative to `histOrigin`.
 * Keeping `histOrigin <= fastest <= histOrigin + HIST_REBASE_DRIFT_MS` guarantees that
 * `fastest + MAX_TARGET_DELAY_MS <= histOrigin + 164 < HIST_OVERFLOW_BIN (255)`,
 * so p90(late) - fastest is exact under arbitrary RTT step-ups, step-downs, and spikes.
 */
const HIST_BINS = 256;
const HIST_OVERFLOW_BIN = HIST_BINS - 1;
const HIST_HEADROOM_MS = 8;
const HIST_REBASE_DRIFT_MS = 128;
/** While touching the screen, bias target buffer delay toward 0ms for instant visual response. */
const TOUCH_BOOST_MS = 500;
/** The phone's clock restarted, or the link stopped for so long that catching up makes no sense. */
const RESYNC_MS = 1500;
/**
 * Convex catch-up curve: gentle (10%) for small deficits <=40ms so natural source frame skips absorb delay
 * without dropping frames, crisp (up to 80%) for 40..120ms Wi-Fi pauses, and rapid (up to 2.2x) for major stalls.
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
/** Consecutive overdue refreshes required to unlatch a 1-frame-behind queue on a clean/low-jitter link. */
const UNLATCH_STREAK = 4;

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

  /** O(1) monotonic deque of (arrivalNow, arrivalNow - ts) for exact sliding-window minimum. */
  private readonly minTimes = new Float64Array(RING_CAP);
  private readonly minLates = new Float64Array(RING_CAP);
  private minHead = 0;
  private minTail = 0;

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

  get depth(): number {
    return this.qSize;
  }

  /** Delay kept on purpose to hide uneven arrivals. */
  get targetDelayMs(): number {
    return this.effectiveTarget(this.lastNow);
  }

  /** How far playback is behind the least delay this link allows. */
  get delayMs(): number {
    if (this.offset === null) return 0;
    const activeTarget = this.effectiveTarget(this.lastNow);
    return Math.max(0, this.offset - this.wanted + activeTarget);
  }

  /** Signals recent touch input so the pacer temporarily biases buffer delay toward 0ms. */
  notifyTouch(now = performance.now()): void {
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

    const cutoff = now - JITTER_WINDOW_MS;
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
    let mHead = this.minHead;
    let mTail = this.minTail;
    while (mHead !== mTail && minTimes[mHead]! < cutoff) {
      mHead = (mHead + 1) & RING_MASK;
    }
    while (mHead !== mTail && minLates[(mTail - 1) & RING_MASK]! >= late) {
      mTail = (mTail - 1) & RING_MASK;
    }
    const nextMTail = (mTail + 1) & RING_MASK;
    if (nextMTail === mHead) {
      mHead = (mHead + 1) & RING_MASK;
    }
    minTimes[mTail] = now;
    minLates[mTail] = late;
    this.minHead = mHead;
    this.minTail = nextMTail;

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

    if (this.arrSize === RING_CAP) {
      hist[arrBins[this.arrHead]!]!--;
      this.arrHead = (this.arrHead + 1) & RING_MASK;
      this.arrSize--;
    }
    const tail = (this.arrHead + this.arrSize) & RING_MASK;
    arrTimes[tail] = now;
    arrLates[tail] = late;
    arrBins[tail] = bin;
    hist[bin]!++;
    this.arrSize++;

    // Scan at most MAX_TARGET_DELAY_MS bins starting from fastest's rounded bin.
    // Monotonicity guarantees every active sample has bin >= startBin.
    const startBin = Math.floor(fastest - this.histOrigin + 0.5);
    const maxScanBin = startBin + MAX_TARGET_DELAY_MS - 1;
    const rank = ((this.arrSize - 1) * JITTER_PERCENTILE) | 0;
    let cum = 0;
    let targetDelay = MAX_TARGET_DELAY_MS;
    for (let b = startBin; b <= maxScanBin; b++) {
      cum += hist[b]!;
      if (cum > rank) {
        targetDelay = b - startBin;
        break;
      }
    }

    this.target = targetDelay;
    this.wanted = fastest + this.effectiveTarget(now);
  }

  push(frame: T, ts: number, now: number): void {
    this.lastNow = now;
    this.slew(now);
    if (this.offset === null) {
      this.offset = Math.max(this.wanted, now - ts);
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

    // On a clean or touch-boosted link, unlatch if the queue stays persistently 1 refresh behind live.
    if (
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

  /** Empties the queue except for the newest [keep] frames. */
  drop(keep: number, skip: (frame: T) => void): void {
    let dropped = false;
    while (this.qSize > keep) {
      const frame = this.qFrames[this.qHead]!;
      this.qFrames[this.qHead] = undefined;
      this.qHead = (this.qHead + 1) & this.qMask;
      this.qSize--;
      dropped = true;
      skip(frame);
    }
    if (dropped) {
      // Discarded frames jumped playback forward in media time; re-anchor offset cleanly on next push/draw.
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
    return now - this.lastTouchAt < TOUCH_BOOST_MS ? 0 : this.target;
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
    if (this.hasLast) {
      this.wanted = this.fastest + this.effectiveTarget(now);
    }
    if (this.offset === null || elapsed <= 0) return;
    const behind = this.offset - this.wanted;
    if (behind > 0) {
      let speed: number;
      if (behind <= CATCH_UP_GENTLE_END_MS) {
        speed = CATCH_UP_GENTLE;
      } else if (behind <= CATCH_UP_CRISP_END_MS) {
        const frac = (behind - CATCH_UP_GENTLE_END_MS) / (CATCH_UP_CRISP_END_MS - CATCH_UP_GENTLE_END_MS);
        speed = CATCH_UP_GENTLE + frac * (CATCH_UP_CRISP_MAX - CATCH_UP_GENTLE);
      } else {
        const frac = Math.min(1, (behind - CATCH_UP_CRISP_END_MS) / CATCH_UP_STALL_SPAN_MS);
        speed = CATCH_UP_CRISP_MAX + frac * (CATCH_UP_STALL_MAX - CATCH_UP_CRISP_MAX);
      }
      this.offset -= Math.min(behind, elapsed * speed);
    } else {
      this.offset += Math.min(-behind, elapsed * SLOW_DOWN);
    }
  }
}
