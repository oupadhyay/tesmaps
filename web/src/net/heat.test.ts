import { expect, it } from "vitest";
import { HeatOffer } from "./heat.ts";

it("offers 720p once for each new level of heat", () => {
  const offer = new HeatOffer();
  const at = (thermal: number) => offer.shouldOffer(thermal, "1080p60");
  expect([0, 1, 1, 0, 1, 2, 2].map(at)).toEqual([false, true, false, false, false, true, false]);
  expect(new HeatOffer().shouldOffer(3, "720p60")).toBe(false);
  expect(new HeatOffer().shouldOffer(3, "720p30")).toBe(false);
});

it("offers again on the next trip, although the car kept the page open", () => {
  const offer = new HeatOffer();
  const hour = 3_600_000;
  const at = (hours: number, thermal: number) => offer.shouldOffer(thermal, "1080p60", 1e12 + hours * hour);
  // The drives of December 26 and 28: the first heat of the second one gave no offer for 15 minutes.
  expect([at(0, 1), at(0.5, 1), at(1.9, 1), at(46, 0), at(46.1, 1), at(46.3, 1), at(46.4, 2)]).toEqual([
    true, false, false, false, true, false, true
  ]);
});
