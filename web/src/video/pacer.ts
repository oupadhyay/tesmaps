/** Decides when each decoded frame is drawn, from the phone's timestamps instead of the uneven arrival times. */

/** Added delay never exceeds this, however uneven the link is. Longer stalls show as a pause, then a catch-up. */
export const MAX_TARGET_DELAY_MS = 50;
const JITTER_WINDOW_MS = 5000;
const JITTER_PERCENTILE = 0.9;
/** The phone's clock restarted, or the link stopped for so long that catching up makes no sense. */
const RESYNC_MS = 1500;
/** While catching up, playback runs 15% to 80% faster, more when it is further behind. */
const CATCH_UP_MIN = 0.15;
const CATCH_UP_MAX = 0.8;
const CATCH_UP_FULL_AT_MS = 100;
/** Growing the buffer slows playback by this much. */
const SLOW_DOWN = 0.05;
const DEFAULT_REFRESH_MS = 1000 / 60;
/** A frame may be drawn this part of a refresh before its time, because the next chance is a whole refresh later. */
const EARLY_SHARE = 0.25;
/**
 * The frame behind the oldest may be this many refreshes late before the oldest loses its turn. Each one more hides
 * more pauses and costs up to 16 ms of delay after a pause: see `node perf/pacing.mjs`.
 */
const LATE_REFRESHES = 1.5;
/**
 * After a pause, a frame or two can stay in the queue for good, because a 60 Hz screen draws 60 frames per second
 * no faster than they come. They hide the next pause. When none came for this long, one of them is skipped.
 */
const SPARE_WINDOW_MS = 10_000;
/** A frame counts as spare only if it was decoded this long before the refresh that could have drawn it. */
const SPARE_MARGIN_MS = 3;

interface Queued<T> {
  readonly frame: T;
  readonly ts: number;
  /** When it was decoded. */
  readonly readyAt: number;
}

/** Index of the first value that is not below [value]. */
function lowerBound(sorted: readonly number[], value: number): number {
  let low = 0;
  let high = sorted.length;
  while (low < high) {
    const middle = (low + high) >> 1;
    if (sorted[middle]! < value) low = middle + 1;
    else high = middle;
  }
  return low;
}

export class FramePacer<T> {
  private readonly queue: Queued<T>[] = [];
  /** [arrival, arrival - timestamp] of recent frames, oldest first. */
  private readonly arrivals: (readonly [number, number])[] = [];
  /** The second numbers of [arrivals] in order. Kept, because sorting 300 numbers for each frame costs more. */
  private readonly lates: number[] = [];
  /** Local draw time minus timestamp. */
  private offset: number | null = null;
  /** The offset that this link needs: its fastest delivery plus the usual jitter. */
  private wanted = 0;
  private target = 0;
  private lastSlewAt = 0;
  private lastRefreshAt = 0;
  private refreshMs = DEFAULT_REFRESH_MS;
  /** Least time that a frame waited although it could have been drawn, since [spareSince]. */
  private spareMs = Number.POSITIVE_INFINITY;
  private spareSince = 0;

  get depth(): number {
    return this.queue.length;
  }

  /** Delay kept on purpose to hide uneven arrivals. */
  get targetDelayMs(): number {
    return this.target;
  }

  /** How far playback is behind the least delay this link allows. */
  get delayMs(): number {
    return this.offset === null ? 0 : Math.max(0, this.offset - this.wanted + this.target);
  }

  /** Call for each frame as it arrives, before decoding. */
  onArrival(ts: number, now: number): void {
    const late = now - ts;
    const previous = this.arrivals.at(-1);
    if (previous && Math.abs(late - previous[1]) > RESYNC_MS) {
      this.arrivals.length = 0;
      this.lates.length = 0;
      this.offset = null;
    }
    this.arrivals.push([now, late]);
    this.lates.splice(lowerBound(this.lates, late), 0, late);
    while (this.arrivals[0]![0] < now - JITTER_WINDOW_MS) {
      this.lates.splice(lowerBound(this.lates, this.arrivals.shift()![1]), 1);
    }

    const fastest = this.lates[0]!;
    this.target = Math.min(MAX_TARGET_DELAY_MS, this.lates[Math.floor((this.lates.length - 1) * JITTER_PERCENTILE)]! - fastest);
    this.wanted = fastest + this.target;
  }

  push(frame: T, ts: number, now: number): void {
    this.slew(now);
    if (this.offset === null) {
      this.offset = Math.max(this.wanted, now - ts);
    } else if (this.queue.length === 0 && now - ts > this.offset) {
      // Playback ran dry. Continue from this frame and catch up from there, so that the picture does not jump.
      this.offset = now - ts;
    }
    this.queue.push({ frame, ts, readyAt: now });
  }

  /** The frame to draw at the display refresh of [now], or null. Frames that lost their turn go to [skip]. */
  next(now: number, skip: (frame: T) => void): T | null {
    const sinceRefresh = now - this.lastRefreshAt;
    this.lastRefreshAt = now;
    if (sinceRefresh > 4 && sinceRefresh < 40) this.refreshMs += (sinceRefresh - this.refreshMs) * 0.05;
    this.slew(now);
    const oldest = this.queue[0];
    if (!oldest) return null;
    // The clock jumped while pictures were waiting. Start again from the first one: decoding goes on only when
    // pictures leave this queue, so waiting for a new one to set the clock could wait forever.
    if (this.offset === null || oldest.ts + this.offset - now > RESYNC_MS) this.offset = now - oldest.ts;

    // Frames due at once are drawn on one refresh each. The oldest loses its turn only when the queue is too late.
    while (this.queue.length > 1 && now - this.queue[1]!.ts - this.offset > this.refreshMs * LATE_REFRESHES) {
      skip(this.queue.shift()!.frame);
    }
    const head = this.queue[0]!;
    const dueAt = head.ts + this.offset - this.refreshMs * EARLY_SHARE;
    if (now < dueAt) return null;
    this.queue.shift();
    this.spareMs = Math.min(this.spareMs, now - Math.max(dueAt, head.readyAt));
    if (now - this.spareSince < SPARE_WINDOW_MS) return head.frame;

    const isSpare = this.spareMs > this.refreshMs + SPARE_MARGIN_MS;
    this.spareMs = Number.POSITIVE_INFINITY;
    this.spareSince = now;
    const following = isSpare ? this.queue.shift() : undefined;
    if (!following) return head.frame;
    skip(head.frame);
    return following.frame;
  }

  /** Empties the queue except for the newest [keep] frames. */
  drop(keep: number, skip: (frame: T) => void): void {
    while (this.queue.length > keep) skip(this.queue.shift()!.frame);
  }

  reset(): void {
    this.queue.length = 0;
    this.arrivals.length = 0;
    this.lates.length = 0;
    this.offset = null;
    this.target = 0;
  }

  private slew(now: number): void {
    // The time of a refresh can be a little before that of a frame that was decoded just now.
    const elapsed = Math.max(0, now - this.lastSlewAt);
    this.lastSlewAt = Math.max(now, this.lastSlewAt);
    if (this.offset === null) return;
    const behind = this.offset - this.wanted;
    if (behind > 0) {
      const speed = Math.max(CATCH_UP_MIN, Math.min(1, behind / CATCH_UP_FULL_AT_MS) * CATCH_UP_MAX);
      this.offset -= Math.min(behind, elapsed * speed);
    } else {
      this.offset += Math.min(-behind, elapsed * SLOW_DOWN);
    }
  }
}
