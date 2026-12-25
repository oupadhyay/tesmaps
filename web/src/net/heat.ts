import type { VideoPreset } from "../protocol/wire.ts";

/** Decides when to offer 720p. Each new level of heat gives one offer, so a declined offer does not come back. */
export class HeatOffer {
  private offeredAt = 0;

  /** [thermal] is Android's status: 0 is cool, 1 light throttling, 2 moderate. */
  shouldOffer(thermal: number, preset: VideoPreset): boolean {
    if (preset === "720p60" || thermal <= this.offeredAt) return false;
    this.offeredAt = thermal;
    return true;
  }
}
