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

interface Queued<T> {
  readonly frame: T;
  readonly ts: number;
}

export class FramePacer<T> {
  private readonly queue: Queued<T>[] = [];
  /** [arrival, arrival - timestamp] of recent frames, oldest first. */
  private readonly arrivals: (readonly [number, number])[] = [];
  /** Local draw time minus timestamp. */
  private offset: number | null = null;
  /** The offset that this link needs: its fastest delivery plus the usual jitter. */
  private wanted = 0;
  private target = 0;
  private lastSlewAt = 0;
  private lastRefreshAt = 0;
  private refreshMs = DEFAULT_REFRESH_MS;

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
      this.offset = null;
    }
    this.arrivals.push([now, late]);
    while (this.arrivals[0]![0] < now - JITTER_WINDOW_MS) this.arrivals.shift();

    const sorted = this.arrivals.map((a) => a[1]).sort((a, b) => a - b);
    const fastest = sorted[0]!;
    this.target = Math.min(MAX_TARGET_DELAY_MS, sorted[Math.floor((sorted.length - 1) * JITTER_PERCENTILE)]! - fastest);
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
    this.queue.push({ frame, ts });
  }

  /** The frame to draw at this display refresh, or null. Frames that lost their turn go to [skip]. */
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

    // Two frames due at once are drawn on two refreshes. Only when a third one is due does the first lose its turn.
    while (this.queue.length > 1 && now - this.queue[1]!.ts - this.offset > this.refreshMs) {
      skip(this.queue.shift()!.frame);
    }
    const head = this.queue[0];
    if (!head || now - head.ts - this.offset < -this.refreshMs / 2) return null;
    this.queue.shift();
    return head.frame;
  }

  /** Empties the queue except for the newest [keep] frames. */
  drop(keep: number, skip: (frame: T) => void): void {
    while (this.queue.length > keep) skip(this.queue.shift()!.frame);
  }

  reset(): void {
    this.queue.length = 0;
    this.arrivals.length = 0;
    this.offset = null;
    this.target = 0;
  }

  private slew(now: number): void {
    const elapsed = now - this.lastSlewAt;
    this.lastSlewAt = now;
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
