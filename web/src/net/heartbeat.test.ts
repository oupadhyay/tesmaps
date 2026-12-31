import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Heartbeat, HEARTBEAT_MS, isHeartbeatOn } from "./heartbeat.ts";

function makeWriter(opts: { backpressure?: boolean; fail?: boolean } = {}) {
  const sent: Uint8Array[] = [];
  let release: (() => void) | null = null;
  const stream = new WritableStream<Uint8Array>(
    {
      write(chunk) {
        if (opts.fail) return Promise.reject(new Error("datagram write failed"));
        sent.push(chunk.slice());
        if (opts.backpressure) {
          return new Promise<void>((res) => {
            release = res;
          });
        }
      }
    },
    new CountQueuingStrategy({ highWaterMark: 1 })
  );
  const writer = stream.getWriter();
  writer.closed.catch(() => {});
  return { sent, writer, release: () => release?.() };
}

describe("Heartbeat", () => {
  beforeEach(() => void vi.useFakeTimers({ now: 0 }));
  afterEach(() => void vi.useRealTimers());

  it("beats with 1-byte [0x00] in every other minute, and stops cleanly", async () => {
    const { sent, writer } = makeWriter();
    const heartbeat = Heartbeat.start(() => writer)!;
    await vi.advanceTimersByTimeAsync(59_999);
    const inFirstMinute = sent.length;
    await vi.advanceTimersByTimeAsync(60_000);
    const afterSecond = sent.length;
    await vi.advanceTimersByTimeAsync(1000);
    heartbeat.stop();
    const atStop = sent.length;
    await vi.advanceTimersByTimeAsync(5000);

    expect(inFirstMinute).toBeGreaterThan(0.95 * (60_000 / HEARTBEAT_MS));
    expect(afterSecond).toBe(inFirstMinute);
    expect(atStop).toBeGreaterThan(afterSecond);
    expect(sent.length).toBe(atStop);
    expect(sent.every((b) => b.byteLength === 1 && b[0] === 0)).toBe(true);
    writer.releaseLock();
  });

  it("skips beats under backpressure when desiredSize <= 0", async () => {
    const { sent, writer, release } = makeWriter({ backpressure: true });
    const heartbeat = Heartbeat.start(() => writer)!;
    await vi.advanceTimersByTimeAsync(HEARTBEAT_MS * 5);
    expect(sent).toHaveLength(1);
    release();
    await vi.advanceTimersByTimeAsync(HEARTBEAT_MS);
    expect(sent).toHaveLength(2);
    heartbeat.stop();
    writer.releaseLock();
  });

  it("notifies onWriteError when the shared writer fails", async () => {
    const { writer } = makeWriter({ fail: true });
    let activeWriter: WritableStreamDefaultWriter<Uint8Array> | null = writer;
    const onErr = vi.fn(() => {
      activeWriter = null;
    });
    const heartbeat = Heartbeat.start(() => activeWriter, onErr)!;
    await vi.advanceTimersByTimeAsync(HEARTBEAT_MS * 2);
    expect(onErr).toHaveBeenCalledTimes(1);
    expect(onErr).toHaveBeenCalledWith(writer);
    heartbeat.stop();
  });

  it("can be on all the time or off", () => {
    expect(isHeartbeatOn(60_000)).toBe(false);
    expect(isHeartbeatOn(60_000, 50, 0)).toBe(true);
    expect(isHeartbeatOn(0, 0)).toBe(false);
  });

  it("returns null when no writer is available", () => {
    expect(Heartbeat.start(() => null)).toBeNull();
  });

  it("invokes setInterval and clearInterval as methods on window (no Illegal invocation)", () => {
    const { writer } = makeWriter();
    let setReceiver: unknown = null;
    let clearReceiver: unknown = null;
    const fakeWindow: Record<string, unknown> = {};
    fakeWindow.setInterval = function (this: unknown, fn: () => void, ms: number) {
      setReceiver = this;
      if (this !== fakeWindow) throw new TypeError("Illegal invocation");
      return globalThis.setInterval(fn, ms);
    };
    fakeWindow.clearInterval = function (this: unknown, id: ReturnType<typeof globalThis.setInterval>) {
      clearReceiver = this;
      if (this !== fakeWindow) throw new TypeError("Illegal invocation");
      globalThis.clearInterval(id);
    };
    vi.stubGlobal("window", fakeWindow);
    try {
      const heartbeat = Heartbeat.start(() => writer);
      expect(heartbeat).not.toBeNull();
      expect(setReceiver).toBe(fakeWindow);
      heartbeat!.stop();
      expect(clearReceiver).toBe(fakeWindow);
    } finally {
      vi.unstubAllGlobals();
      writer.releaseLock();
    }
  });
});
