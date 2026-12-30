import { afterEach, describe, expect, it, vi } from "vitest";
import {
  CTRL_TYPE_TOUCH,
  decodeTouchPacket,
  TOUCH_ACTION_DOWN,
  TOUCH_ACTION_MOVE,
  TOUCH_ACTION_UP,
  TOUCH_MAGIC
} from "../protocol/wire.ts";
import { TesmapsTransport } from "./transport.ts";

interface FakeWtOptions {
  withDatagrams?: boolean;
  maxDatagramSize?: number;
  failDatagramWrite?: boolean;
  datagramBackpressure?: boolean;
}

function makeFakeWebTransport(opts: FakeWtOptions = {}) {
  const controlWrites: Uint8Array[] = [];
  const datagramWrites: Uint8Array[] = [];
  let releasePendingDatagram: (() => void) | null = null;
  let resolveClosed!: () => void;
  const closed = new Promise<{ reason?: string }>((res) => {
    resolveClosed = () => res({ reason: "test-done" });
  });

  const controlWritable = new WritableStream<Uint8Array>({
    write(chunk) {
      controlWrites.push(chunk.slice());
    }
  });
  const controlReadable = new ReadableStream<Uint8Array>({
    start() {}
  });
  const incomingUni = new ReadableStream<ReadableStream<Uint8Array>>({
    start() {}
  });

  const datagrams = opts.withDatagrams
    ? {
        maxDatagramSize: opts.maxDatagramSize ?? 1200,
        readable: new ReadableStream<Uint8Array>({ start() {} }),
        writable: new WritableStream<Uint8Array>(
          {
            write(chunk) {
              if (opts.failDatagramWrite) {
                return Promise.reject(new Error("datagrams unsupported"));
              }
              datagramWrites.push(chunk.slice());
              if (opts.datagramBackpressure) {
                return new Promise<void>((res) => {
                  releasePendingDatagram = res;
                });
              }
            }
          },
          new CountQueuingStrategy({ highWaterMark: 1 })
        )
      }
    : undefined;

  class FakeWT {
    readonly ready = Promise.resolve();
    readonly closed = closed;
    readonly datagrams = datagrams;
    readonly incomingUnidirectionalStreams = incomingUni;
    readonly incomingBidirectionalStreams = new ReadableStream({ start() {} });
    createBidirectionalStream() {
      return Promise.resolve({ readable: controlReadable, writable: controlWritable });
    }
    createUnidirectionalStream() {
      return Promise.resolve(controlWritable);
    }
    close() {
      resolveClosed();
    }
  }

  return { FakeWT, controlWrites, datagramWrites, releaseDatagram: () => releasePendingDatagram?.() };
}

function stubBrowser(FakeWT: unknown) {
  vi.stubGlobal("WebTransport", FakeWT);
  vi.stubGlobal("fetch", vi.fn().mockRejectedValue(new Error("offline")));
  vi.stubGlobal("window", {
    location: { protocol: "https:", host: "127.0.0.1:4433" },
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: () => 1,
    clearInterval: () => {}
  });
}

async function flushMicrotasks(): Promise<void> {
  for (let i = 0; i < 8; i++) {
    await Promise.resolve();
  }
}

describe("TesmapsTransport WebTransport datagram touch", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("sends MOVE over unreliable datagrams as raw 0x10 payload while keeping DOWN/UP reliable on control bidi", async () => {
    const { FakeWT, controlWrites, datagramWrites } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200
    });
    stubBrowser(FakeWT);

    let connected = false;
    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: () => {
        connected = true;
      },
      onDisconnected: () => {},
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });

    transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();
    expect(connected).toBe(true);

    const ptrs = [{ pointerId: 0, xNorm: 32768, yNorm: 16384 }];
    expect(transport.sendTouch(TOUCH_ACTION_DOWN, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_UP, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    // MOVE went over datagrams with raw 0x10 payload (no 5-byte control framing).
    expect(datagramWrites).toHaveLength(1);
    expect(datagramWrites[0]![0]).toBe(TOUCH_MAGIC);
    const decodedMove = decodeTouchPacket(datagramWrites[0]!);
    expect(decodedMove.action).toBe(TOUCH_ACTION_MOVE);
    expect(decodedMove.pointers).toEqual(ptrs);

    // DOWN and UP stayed on reliable control bidi stream framed with CTRL_TYPE_TOUCH (0x10).
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(2);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_DOWN);
    expect(decodeTouchPacket(touchControlFrames[1]!.subarray(5)).action).toBe(TOUCH_ACTION_UP);

    transport.disconnect();
  });

  it("falls back to reliable control bidi when datagrams are unavailable or maxDatagramSize is 0", async () => {
    const { FakeWT, controlWrites, datagramWrites } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 0
    });
    stubBrowser(FakeWT);

    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: () => {},
      onDisconnected: () => {},
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });

    transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();

    const ptrs = [{ pointerId: 0, xNorm: 1000, yNorm: 2000 }];
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    expect(datagramWrites).toHaveLength(0);
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);

    transport.disconnect();
  });

  it("disables datagram writer after write rejection and falls back to control bidi on subsequent moves", async () => {
    const { FakeWT, controlWrites } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200,
      failDatagramWrite: true
    });
    stubBrowser(FakeWT);

    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: () => {},
      onDisconnected: () => {},
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });

    transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();

    const ptrs = [{ pointerId: 0, xNorm: 1000, yNorm: 2000 }];
    // First move triggers datagram rejection -> writer released.
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();
    // Second move falls back cleanly onto reliable control stream.
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);

    transport.disconnect();
  });

  it("drops backpressured unreliable MOVE datagrams instead of queueing unboundedly or spilling onto control bidi", async () => {
    const { FakeWT, controlWrites, datagramWrites, releaseDatagram } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200,
      datagramBackpressure: true
    });
    stubBrowser(FakeWT);

    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: () => {},
      onDisconnected: () => {},
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });

    transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();

    const ptrs = [{ pointerId: 0, xNorm: 1000, yNorm: 2000 }];
    // First move fills the highWaterMark=1 datagram queue (desiredSize drops to 0).
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    // Subsequent moves under backpressure must be dropped cleanly (return false) and NOT spilled to control bidi.
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(false);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(false);
    // Explicit reliable MOVE (e.g., flushed before PDOWN) still routes onto reliable control bidi!
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs, true)).toBe(true);
    await flushMicrotasks();

    expect(datagramWrites).toHaveLength(1);
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);

    releaseDatagram();
    await flushMicrotasks();
    // Once backpressure clears, datagram moves resume.
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();
    expect(datagramWrites).toHaveLength(2);

    transport.disconnect();
  });
});
