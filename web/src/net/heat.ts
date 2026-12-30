import type { VideoPreset } from "../protocol/wire.ts";

/** Longer than a stop, shorter than the time between two trips. */
const FORGET_MS = 2 * 60 * 60 * 1000;

/**
 * Decides when to offer 720p. Each new level of heat gives one offer, so a declined offer does not come back during
 * a trip. The car can keep the page open for days, so an old offer does not count on the next trip.
 */
export class HeatOffer {
  private offeredAt = 0;
  private offeredMs = 0;

  /** [thermal] is Android's status: 0 is cool, 1 light throttling, 2 moderate. */
  shouldOffer(thermal: number, preset: VideoPreset, nowMs = Date.now()): boolean {
    if (nowMs - this.offeredMs > FORGET_MS) this.offeredAt = 0;
    if (preset !== "1080p60" || thermal <= this.offeredAt) return false;
    this.offeredAt = thermal;
    this.offeredMs = nowMs;
    return true;
  }
}
