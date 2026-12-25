import { expect, it } from "vitest";
import { HeatOffer } from "./heat.ts";

it("offers 720p once for each new level of heat", () => {
  const offer = new HeatOffer();
  const at = (thermal: number) => offer.shouldOffer(thermal, "1080p60");
  expect([0, 1, 1, 0, 1, 2, 2].map(at)).toEqual([false, true, false, false, false, true, false]);
  expect(new HeatOffer().shouldOffer(3, "720p60")).toBe(false);
});
