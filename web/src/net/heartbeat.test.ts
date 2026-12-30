import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Heartbeat, HEARTBEAT_MS, isHeartbeatOn } from "./heartbeat.ts";

function datagrams() {
  const sent: number[] = [];
  return { sent, outgoingMaxAge: null as number | null, writable: new WritableStream<Uint8Array>({ write: (d) => void sent.push(d.byteLength) }) };
}

describe("Heartbeat", () => {
  beforeEach(() => void vi.useFakeTimers({ now: 0 }));
  afterEach(() => void vi.useRealTimers());

  it("beats in every other minute, and stops", async () => {
    const link = datagrams();
    const heartbeat = Heartbeat.start(link)!;
    await vi.advanceTimersByTimeAsync(59_999);
    const inFirstMinute = link.sent.length;
    await vi.advanceTimersByTimeAsync(60_000);
    const afterSecond = link.sent.length;
    await vi.advanceTimersByTimeAsync(1000);
    heartbeat.stop();
    const atStop = link.sent.length;
    await vi.advanceTimersByTimeAsync(5000);

    expect(inFirstMinute).toBeGreaterThan(0.95 * (60_000 / HEARTBEAT_MS));
    expect(afterSecond).toBe(inFirstMinute);
    expect(atStop).toBeGreaterThan(afterSecond);
    expect(link.sent.length).toBe(atStop);
    expect(Math.max(...link.sent)).toBe(1);
  });

  it("can be on all the time or off", () => {
    expect(isHeartbeatOn(60_000)).toBe(false);
    expect(isHeartbeatOn(60_000, 50, 0)).toBe(true);
    expect(isHeartbeatOn(0, 0)).toBe(false);
  });

  it("does nothing in a browser without datagrams", () => {
    expect(Heartbeat.start(undefined)).toBeNull();
  });
});
