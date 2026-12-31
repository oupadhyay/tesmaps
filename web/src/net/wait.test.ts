import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { waitForPhone, type PhoneSetup } from "./mode.ts";

const SETUP: PhoneSetup = { mode: "wt", page: null, flags: new Set() };
const after = (ms: number, value: PhoneSetup | null) => new Promise<PhoneSetup | null>((done) => setTimeout(() => done(value), ms));

describe("waitForPhone", () => {
  beforeEach(() => void vi.useFakeTimers());
  afterEach(() => void vi.useRealTimers());

  it("does not wait for a lost question when a later one is answered", async () => {
    const backAt = 1000;
    let asked = 0;
    const ask = () => {
      asked++;
      return after(performance.now() >= backAt ? 10 : 60_000, SETUP);
    };
    const answer = waitForPhone(5000, ask);
    await vi.advanceTimersByTimeAsync(backAt + 320);
    expect(await answer).toBe(SETUP);
    expect(asked).toBeLessThan(6);
  });

  it("gives up in time, and stops asking", async () => {
    const ask = vi.fn(() => after(60_000, SETUP));
    const answer = waitForPhone(2000, ask);
    await vi.advanceTimersByTimeAsync(2000);
    expect(await answer).toBeNull();
    const asked = ask.mock.calls.length;
    await vi.advanceTimersByTimeAsync(2000);
    expect(ask).toHaveBeenCalledTimes(asked);
  });

  it("does not repeat the question to a server that is not the phone", async () => {
    const ask = vi.fn(() => after(20, null));
    const answer = waitForPhone(2000, ask);
    await vi.advanceTimersByTimeAsync(30);
    expect(await answer).toBeNull();
    expect(ask).toHaveBeenCalledTimes(1);
  });
});
