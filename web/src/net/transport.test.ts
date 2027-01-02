import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  CTRL_TYPE_TOUCH,
  decodeTouchPacket,
  TOUCH_ACTION_DOWN,
  TOUCH_ACTION_MOVE,
  TOUCH_ACTION_UP,
  TOUCH_MAGIC
} from "../protocol/wire.ts";
import { HEARTBEAT_MS } from "./heartbeat.ts";
import type { PageFlag } from "./mode.ts";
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
  let getWriterCalls = 0;
  let lastDatagramWritable: WritableStream<Uint8Array> | undefined;
  let lastDatagrams: WebTransportDatagrams | undefined;

  function buildDatagrams(): WebTransportDatagrams | undefined {
    if (!opts.withDatagrams) return undefined;
    const datagramWritable = new WritableStream<Uint8Array>(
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
    );
    const origGetWriter = datagramWritable.getWriter.bind(datagramWritable);
    datagramWritable.getWriter = () => {
      getWriterCalls++;
      return origGetWriter();
    };
    const dg: WebTransportDatagrams = {
      maxDatagramSize: opts.maxDatagramSize ?? 1200,
      outgoingMaxAge: null,
      readable: new ReadableStream<Uint8Array>({ start() {} }),
      writable: datagramWritable
    };
    lastDatagramWritable = datagramWritable;
    lastDatagrams = dg;
    return dg;
  }

  class FakeWT {
    static instances = 0;
    readonly ready = Promise.resolve();
    readonly closed: Promise<{ reason?: string }>;
    readonly datagrams: WebTransportDatagrams | undefined;
    readonly incomingUnidirectionalStreams = new ReadableStream<ReadableStream<Uint8Array>>({ start() {} });
    readonly incomingBidirectionalStreams = new ReadableStream({ start() {} });
    private readonly controlWritable = new WritableStream<Uint8Array>({
      write(chunk) {
        controlWrites.push(chunk.slice());
      }
    });
    private readonly controlReadable = new ReadableStream<Uint8Array>({ start() {} });
    private resolveClosed!: () => void;

    constructor() {
      FakeWT.instances++;
      this.datagrams = buildDatagrams();
      this.closed = new Promise<{ reason?: string }>((res) => {
        this.resolveClosed = () => res({ reason: "test-done" });
      });
    }
    createBidirectionalStream() {
      return Promise.resolve({ readable: this.controlReadable, writable: this.controlWritable });
    }
    createUnidirectionalStream() {
      return Promise.resolve(this.controlWritable);
    }
    close() {
      this.resolveClosed();
    }
  }

  return {
    FakeWT,
    controlWrites,
    datagramWrites,
    get datagrams() {
      return lastDatagrams;
    },
    get datagramWritable() {
      return lastDatagramWritable;
    },
    getWriterCalls: () => getWriterCalls,
    releaseDatagram: () => releasePendingDatagram?.()
  };
}

function stubWtBrowser(FakeWT: unknown, flags: readonly PageFlag[] = [], useRealGlobalWindow = false) {
  vi.stubGlobal("WebTransport", FakeWT);
  vi.stubGlobal("fetch", (url: string) =>
    Promise.resolve(
      new Response(
        JSON.stringify(
          String(url).includes("code") ? { ok: true } : { transport: "wt", ...(flags.length > 0 ? { flags } : {}) }
        ),
        { status: 200 }
      )
    )
  );
  if (useRealGlobalWindow) {
    vi.stubGlobal("window", globalThis);
    vi.stubGlobal("location", { protocol: "https:", host: "127.0.0.1:4433" });
  } else {
    vi.stubGlobal("window", {
      location: { protocol: "https:", host: "127.0.0.1:4433" },
      setTimeout: () => 1,
      clearTimeout: () => {},
      setInterval: () => 1,
      clearInterval: () => {}
    });
  }
}

async function flushMicrotasks(): Promise<void> {
  for (let i = 0; i < 12; i++) {
    await Promise.resolve();
  }
}

describe("TesmapsTransport WebTransport flags ('datagram_touch' & 'heartbeat')", () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("all flags OFF (0.4.1 default): keeps all touch on reliable control bidi, never locks datagrams, sends no heartbeat", async () => {
    vi.useFakeTimers({ now: 0 });
    const wtMock = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200
    });
    const { FakeWT, controlWrites, datagramWrites, getWriterCalls } = wtMock;
    stubWtBrowser(FakeWT, [], true);

    const seenFlags: ReadonlySet<PageFlag>[] = [];
    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onFlagsChange: (f) => seenFlags.push(f),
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

    expect(seenFlags).toHaveLength(1);
    expect(seenFlags[0]!.size).toBe(0);
    expect(getWriterCalls()).toBe(0);
    expect(wtMock.datagrams?.outgoingMaxAge).toBeNull();
    expect(transport.heartbeatMs).toBe(0);

    const ptrs = [{ pointerId: 0, xNorm: 32768, yNorm: 16384 }];
    expect(transport.sendTouch(TOUCH_ACTION_DOWN, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_UP, 0, ptrs)).toBe(true);
    await vi.advanceTimersByTimeAsync(250);

    expect(datagramWrites).toHaveLength(0);
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(3);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_DOWN);
    expect(decodeTouchPacket(touchControlFrames[1]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);
    expect(decodeTouchPacket(touchControlFrames[2]!.subarray(5)).action).toBe(TOUCH_ACTION_UP);

    transport.disconnect();
  });

  it("with 'datagram_touch' ON: sends MOVE as raw 0x10 datagram while keeping DOWN/UP on reliable control bidi", async () => {
    const { FakeWT, controlWrites, datagramWrites, getWriterCalls } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200
    });
    stubWtBrowser(FakeWT, ["datagram_touch"]);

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
    expect(getWriterCalls()).toBe(1);
    expect(transport.heartbeatMs).toBe(0);

    const ptrs = [{ pointerId: 0, xNorm: 32768, yNorm: 16384 }];
    expect(transport.sendTouch(TOUCH_ACTION_DOWN, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_UP, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    expect(datagramWrites).toHaveLength(1);
    expect(datagramWrites[0]![0]).toBe(TOUCH_MAGIC);
    const decodedMove = decodeTouchPacket(datagramWrites[0]!);
    expect(decodedMove.action).toBe(TOUCH_ACTION_MOVE);
    expect(decodedMove.pointers).toEqual(ptrs);

    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(2);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_DOWN);
    expect(decodeTouchPacket(touchControlFrames[1]!.subarray(5)).action).toBe(TOUCH_ACTION_UP);

    transport.disconnect();
  });

  it("with 'datagram_touch' ON: falls back to reliable control bidi when maxDatagramSize is 0", async () => {
    const { FakeWT, controlWrites, datagramWrites } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 0
    });
    stubWtBrowser(FakeWT, ["datagram_touch"]);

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

  it("with 'datagram_touch' ON: releases writer after write rejection and falls back to control bidi", async () => {
    const { FakeWT, controlWrites } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200,
      failDatagramWrite: true
    });
    stubWtBrowser(FakeWT, ["datagram_touch"]);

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
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);

    transport.disconnect();
  });

  it("with 'datagram_touch' ON: drops backpressured unreliable MOVE without spilling onto control bidi", async () => {
    const { FakeWT, controlWrites, datagramWrites, releaseDatagram } = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200,
      datagramBackpressure: true
    });
    stubWtBrowser(FakeWT, ["datagram_touch"]);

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
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(false);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(false);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs, true)).toBe(true);
    await flushMicrotasks();

    expect(datagramWrites).toHaveLength(1);
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_MOVE);

    releaseDatagram();
    await flushMicrotasks();
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await flushMicrotasks();
    expect(datagramWrites).toHaveLength(2);

    transport.disconnect();
  });

  it("with 'heartbeat' ON alone: sends [0x00] every 50 ms on even minutes and keeps touch on reliable control bidi", async () => {
    vi.useFakeTimers({ now: 0 });
    const wtMock = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200
    });
    const { FakeWT, controlWrites, datagramWrites, getWriterCalls } = wtMock;
    stubWtBrowser(FakeWT, ["heartbeat"], true);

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

    expect(getWriterCalls()).toBe(1);
    expect(wtMock.datagrams?.outgoingMaxAge).toBe(HEARTBEAT_MS);
    expect(transport.heartbeatMs).toBe(HEARTBEAT_MS);

    // Touch MOVE must stay on reliable control bidi when 'datagram_touch' is OFF.
    const ptrs = [{ pointerId: 0, xNorm: 1234, yNorm: 5678 }];
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);

    await vi.advanceTimersByTimeAsync(250);
    expect(datagramWrites.length).toBeGreaterThanOrEqual(4);
    expect(datagramWrites.every((buf) => buf.byteLength === 1 && buf[0] === 0)).toBe(true);

    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(1);

    // Odd minute (60_000 ms): heartbeat pauses.
    vi.setSystemTime(60_000);
    expect(transport.heartbeatMs).toBe(0);
    const beforeOdd = datagramWrites.length;
    await vi.advanceTimersByTimeAsync(250);
    expect(datagramWrites.length).toBe(beforeOdd);

    transport.disconnect();
    expect(wtMock.datagramWritable?.locked).toBe(false);
    expect(transport.heartbeatMs).toBe(0);
  });

  it("with 'datagram_touch' + 'heartbeat' ON simultaneously: shares ONE datagramWriter with zero lock error and clean teardown", async () => {
    vi.useFakeTimers({ now: 0 });
    const wtMock = makeFakeWebTransport({
      withDatagrams: true,
      maxDatagramSize: 1200
    });
    const { FakeWT, controlWrites, datagramWrites, getWriterCalls } = wtMock;
    stubWtBrowser(FakeWT, ["datagram_touch", "heartbeat"], true);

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

    // CRITICAL: WritableStream.getWriter() MUST be called exactly ONCE!
    expect(getWriterCalls()).toBe(1);
    expect(wtMock.datagramWritable?.locked).toBe(true);
    expect(wtMock.datagrams?.outgoingMaxAge).toBe(HEARTBEAT_MS);
    expect(transport.heartbeatMs).toBe(HEARTBEAT_MS);

    const ptrs = [{ pointerId: 0, xNorm: 40000, yNorm: 20000 }];
    expect(transport.sendTouch(TOUCH_ACTION_DOWN, 0, ptrs)).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, ptrs)).toBe(true);
    await vi.advanceTimersByTimeAsync(160);
    expect(transport.sendTouch(TOUCH_ACTION_MOVE, 0, [{ pointerId: 0, xNorm: 41000, yNorm: 21000 }])).toBe(true);
    expect(transport.sendTouch(TOUCH_ACTION_UP, 0, ptrs)).toBe(true);
    await flushMicrotasks();

    // Both 1-byte [0x00] heartbeats AND [0x10, ...] touch MOVE datagrams wrote cleanly through the shared writer!
    const beats = datagramWrites.filter((b) => b.byteLength === 1 && b[0] === 0);
    const touchMoves = datagramWrites.filter((b) => b[0] === TOUCH_MAGIC);
    expect(beats.length).toBeGreaterThanOrEqual(3);
    expect(touchMoves).toHaveLength(2);
    expect(decodeTouchPacket(touchMoves[0]!).action).toBe(TOUCH_ACTION_MOVE);
    expect(decodeTouchPacket(touchMoves[1]!).pointers[0]!.xNorm).toBe(41000);

    // DOWN and UP remained on reliable control bidi.
    const touchControlFrames = controlWrites.filter((buf) => buf[0] === CTRL_TYPE_TOUCH);
    expect(touchControlFrames).toHaveLength(2);
    expect(decodeTouchPacket(touchControlFrames[0]!.subarray(5)).action).toBe(TOUCH_ACTION_DOWN);
    expect(decodeTouchPacket(touchControlFrames[1]!.subarray(5)).action).toBe(TOUCH_ACTION_UP);

    // Disconnect releases the single writer lock and stops heartbeat timers cleanly.
    const countAtDisconnect = datagramWrites.length;
    transport.disconnect();
    expect(wtMock.datagramWritable?.locked).toBe(false);
    expect(transport.heartbeatMs).toBe(0);
    await vi.advanceTimersByTimeAsync(500);
    expect(datagramWrites.length).toBe(countAtDisconnect);
  });

  it("propagates updated PageFlags via onFlagsChange on reconnect", async () => {
    let serverFlags: PageFlag[] = ["touch", "pacer"];
    const { FakeWT } = makeFakeWebTransport({ withDatagrams: true });
    vi.stubGlobal("WebTransport", FakeWT);
    vi.stubGlobal("fetch", () =>
      Promise.resolve(new Response(JSON.stringify({ transport: "wt", flags: serverFlags }), { status: 200 }))
    );
    vi.stubGlobal("window", {
      location: { protocol: "https:", host: "127.0.0.1:4433" },
      setTimeout: () => 1,
      clearTimeout: () => {},
      setInterval: () => 1,
      clearInterval: () => {}
    });

    const received: ReadonlySet<PageFlag>[] = [];
    const transport = new TesmapsTransport({
      onPageBuild: async () => false,
      onFlagsChange: (f) => received.push(f),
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
    expect(received).toHaveLength(1);
    expect(received[0]).toEqual(new Set(["touch", "pacer"]));

    serverFlags = [];
    transport.reconnect();
    await flushMicrotasks();
    expect(received).toHaveLength(2);
    expect(received[1]!.size).toBe(0);

    transport.disconnect();
  });

  it("invalidates in-flight setup, handshake, and closed promises when disconnect() is called", async () => {
    // 1. disconnect() mid-fetchPhoneSetup: resolving fetch later must NOT open WebTransport.
    let resolveFetch!: (resp: Response) => void;
    const { FakeWT: FetchWT } = makeFakeWebTransport({ withDatagrams: true });
    vi.stubGlobal("WebTransport", FetchWT);
    vi.stubGlobal(
      "fetch",
      () =>
        new Promise<Response>((res) => {
          resolveFetch = res;
        })
    );
    vi.stubGlobal("window", {
      location: { protocol: "https:", host: "127.0.0.1:4433" },
      setTimeout: () => 1,
      clearTimeout: () => {},
      setInterval: () => 1,
      clearInterval: () => {}
    });

    const disconnectedFetch: string[] = [];
    const onConnectedFetch = vi.fn();
    const t1 = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: onConnectedFetch,
      onDisconnected: (r) => disconnectedFetch.push(r),
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });
    t1.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    t1.disconnect("Disconnected by user");
    resolveFetch(new Response(JSON.stringify({ transport: "wt", flags: ["outage"] }), { status: 200 }));
    await flushMicrotasks();
    expect(FetchWT.instances).toBe(0);
    expect(onConnectedFetch).not.toHaveBeenCalled();
    expect(disconnectedFetch).toEqual(["Disconnected by user"]);
    expect(t1.getStatus().state).toBe("disconnected");
    expect(t1.getStatus().detail).toBe("Disconnected by user");

    // 2. disconnect() mid-wt.ready: resolving wt.ready later must close stale WT and never connect.
    let resolveReady!: () => void;
    let closedCount = 0;
    class PendingReadyWT {
      static instances = 0;
      readonly ready = new Promise<void>((res) => {
        resolveReady = res;
      });
      readonly closed = new Promise<{ reason?: string }>(() => {});
      readonly incomingUnidirectionalStreams = new ReadableStream<ReadableStream<Uint8Array>>({ start() {} });
      readonly incomingBidirectionalStreams = new ReadableStream({ start() {} });
      constructor() {
        PendingReadyWT.instances++;
      }
      createBidirectionalStream() {
        return Promise.resolve({
          readable: new ReadableStream<Uint8Array>({ start() {} }),
          writable: new WritableStream<Uint8Array>()
        });
      }
      createUnidirectionalStream() {
        return Promise.resolve(new WritableStream<Uint8Array>());
      }
      close() {
        closedCount++;
      }
    }
    stubWtBrowser(PendingReadyWT, []);
    const disconnectedReady: string[] = [];
    const onConnectedReady = vi.fn();
    const t2 = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: onConnectedReady,
      onDisconnected: (r) => disconnectedReady.push(r),
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });
    t2.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();
    expect(PendingReadyWT.instances).toBe(1);
    t2.disconnect("Disconnected by user");
    resolveReady();
    await flushMicrotasks();
    expect(closedCount).toBeGreaterThanOrEqual(1);
    expect(onConnectedReady).not.toHaveBeenCalled();
    expect(disconnectedReady).toEqual(["Disconnected by user"]);
    expect(t2.getStatus().state).toBe("disconnected");
    expect(t2.getStatus().detail).toBe("Disconnected by user");

    // 3. disconnect() while connected on WT: wt.closed settling must NOT emit a duplicate onDisconnected or overwrite detail.
    const { FakeWT: LiveWT } = makeFakeWebTransport({ withDatagrams: true });
    stubWtBrowser(LiveWT, []);
    const disconnectedLive: string[] = [];
    const t3 = new TesmapsTransport({
      onPageBuild: async () => false,
      onStatusChange: () => {},
      onConnected: () => {},
      onDisconnected: (r) => disconnectedLive.push(r),
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });
    t3.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
    await flushMicrotasks();
    expect(t3.isConnected()).toBe(true);
    t3.disconnect("Disconnected by user");
    await flushMicrotasks();
    expect(disconnectedLive).toEqual(["Disconnected by user"]);
    expect(t3.getStatus().state).toBe("disconnected");
    expect(t3.getStatus().detail).toBe("Disconnected by user");
  });
});

const text = (msg: object) => new TextEncoder().encode(JSON.stringify(msg));

/** A phone that is reached only over TCP. */
class FakeSocket {
  static readonly OPEN = 1;
  static all: FakeSocket[] = [];
  static answers = true;
  readyState = 1;
  binaryType = "";
  onopen: () => void = () => {};
  onclose: ((event: { code: number }) => void) | null = null;
  onmessage: (event: { data: Uint8Array }) => void = () => {};
  constructor() {
    FakeSocket.all.push(this);
    setTimeout(() => this.onopen(), 10);
  }
  send(payload: Uint8Array): void {
    const msg = JSON.parse(new TextDecoder().decode(payload)) as { type: string; seq: number };
    if (msg.type === "ping" && FakeSocket.answers) {
      setTimeout(() => this.onmessage({ data: text({ type: "pong", seq: msg.seq, videoSeq: 7 }) }), 10);
    }
  }
  close(): void {
    this.readyState = 3;
  }
}

describe("TesmapsTransport over TCP & 'outage' flag", () => {
  let phoneThere = true;
  let flags: PageFlag[] = [];

  beforeEach(() => {
    vi.useFakeTimers();
    phoneThere = true;
    flags = ["outage"];
    FakeSocket.all = [];
    FakeSocket.answers = true;
    vi.stubGlobal("window", globalThis);
    vi.stubGlobal("location", { protocol: "http:", host: "phone" });
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.stubGlobal("fetch", (url: string) =>
      phoneThere
        ? Promise.resolve({
            ok: true,
            json: () => Promise.resolve(url.includes("code") ? { ok: true } : { transport: "ws", flags })
          })
        : new Promise(() => {})
    );
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  function connect(): TesmapsTransport {
    const transport = new TesmapsTransport({
      onPageBuild: () => Promise.resolve(false),
      onStatusChange: () => {},
      onConnected: () => {},
      onDisconnected: () => {},
      onControlJson: () => {},
      onVideoPacket: () => {},
      onAudioPacket: () => {},
      onRttUpdate: () => {}
    });
    transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 1 });
    return transport;
  }

  it("keeps one connection while the phone answers, also without a new picture", async () => {
    const transport = connect();
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeSocket.all).toHaveLength(1);
    expect(transport.isConnected()).toBe(true);
    transport.disconnect();
  });

  it("opens a new connection within a second when the phone is back but the old one is silent", async () => {
    const transport = connect();
    await vi.advanceTimersByTimeAsync(5000);
    FakeSocket.answers = false;
    phoneThere = false;
    await vi.advanceTimersByTimeAsync(8000);
    expect(FakeSocket.all).toHaveLength(1);

    phoneThere = true;
    await vi.advanceTimersByTimeAsync(1400);
    expect(FakeSocket.all).toHaveLength(2);
    transport.disconnect();
  });

  it.each<{ flag: PageFlag | null; atOnce: number }>([
    { flag: "outage", atOnce: 2 },
    { flag: "touch", atOnce: 1 },
    { flag: null, atOnce: 1 }
  ])("with flag '$flag', $atOnce connection(s) 2.4 s after the phone is back", async ({ flag, atOnce }) => {
    flags = flag ? [flag] : [];
    const transport = connect();
    await vi.advanceTimersByTimeAsync(5000);
    expect(transport.hasFlag("outage")).toBe(flag === "outage");
    FakeSocket.answers = false;
    phoneThere = false;
    await vi.advanceTimersByTimeAsync(3000);
    phoneThere = true;
    await vi.advanceTimersByTimeAsync(2400);
    expect(FakeSocket.all).toHaveLength(atOnce);

    // Without 'outage' it waits for 8 s of silence (TCP_STALL_MS) and then 1 s reconnect delay, as 0.4.1 did.
    await vi.advanceTimersByTimeAsync(6000);
    expect(FakeSocket.all.length).toBeGreaterThanOrEqual(2);
    transport.disconnect();
  });

  it("does not come back after another page took the stream", async () => {
    const transport = connect();
    await vi.advanceTimersByTimeAsync(1000);
    FakeSocket.all[0]!.onclose?.({ code: 4001 });
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeSocket.all).toHaveLength(1);
    transport.disconnect();
  });

  it("without 'outage' (0.4.1): falls back from UDP to TCP on first 5s silence; with 'outage': retries UDP once before TCP relapse", async () => {
    const startUdpSilence = (withOutage: boolean) => {
      const { FakeWT } = makeFakeWebTransport({ withDatagrams: false });
      vi.stubGlobal("WebTransport", FakeWT);
      vi.stubGlobal("fetch", (url: string) =>
        Promise.resolve({
          ok: true,
          json: () =>
            Promise.resolve(
              String(url).includes("code")
                ? { ok: true }
                : { transport: "wt", ...(withOutage ? { flags: ["outage"] } : {}) }
            )
        })
      );
      const transport = new TesmapsTransport({
        onPageBuild: () => Promise.resolve(false),
        onStatusChange: () => {},
        onConnected: () => {},
        onDisconnected: () => {},
        onControlJson: () => {},
        onVideoPacket: () => {},
        onAudioPacket: () => {},
        onRttUpdate: () => {}
      });
      transport.connect({ secret: "TESMAPS1", host: "127.0.0.1", port: 4433 });
      return { transport, wtInstances: () => FakeWT.instances };
    };

    // 0.4.1 ("outage" OFF): holds UDP until STALL_MS (5s), then moves straight to TCP with no 2nd UDP attempt.
    const legacy = startUdpSilence(false);
    await vi.advanceTimersByTimeAsync(4500);
    expect(legacy.wtInstances()).toBe(1);
    expect(legacy.transport.getStatus().mode).toBe("wt");
    await vi.advanceTimersByTimeAsync(1000);
    expect(legacy.wtInstances()).toBe(1);
    expect(legacy.transport.getStatus().mode).toBe("ws");
    legacy.transport.disconnect();

    // "outage" ON: first silence (~2.1s) retries UDP once; second silence (~4.2s relapse) moves to TCP.
    const patient = startUdpSilence(true);
    await vi.advanceTimersByTimeAsync(3000);
    expect(patient.wtInstances()).toBe(2);
    expect(patient.transport.getStatus().mode).toBe("wt");
    await vi.advanceTimersByTimeAsync(2500);
    expect(patient.wtInstances()).toBe(2);
    expect(patient.transport.getStatus().mode).toBe("ws");
    patient.transport.disconnect();
  });

  it("resets sticky TCP fallback back to UDP when the phone starts a new session or returns after being away", async () => {
    let serverSession = "sess-a";
    let reachable = true;
    const { FakeWT } = makeFakeWebTransport({ withDatagrams: false });
    vi.stubGlobal("WebTransport", FakeWT);
    vi.stubGlobal("fetch", (url: string) => {
      if (!reachable) return Promise.reject(new TypeError("offline"));
      return Promise.resolve({
        ok: true,
        json: () =>
          Promise.resolve(
            String(url).includes("code")
              ? { ok: true }
              : { transport: "wt", session: serverSession, flags: ["outage"] }
          )
      });
    });

    const transport = connect();
    // Two UDP silences within RELAPSE_MS -> falls back to TCP (ws) on sess-a.
    await vi.advanceTimersByTimeAsync(5500);
    expect(FakeWT.instances).toBe(2);
    expect(transport.getStatus().mode).toBe("ws");
    expect(transport.getStatus().leftUdp).toBe("went silent");

    // 1. Phone restarts with a new session token ("sess-b"): next reconnect resets chooser and retries UDP.
    serverSession = "sess-b";
    FakeSocket.all[FakeSocket.all.length - 1]!.onclose?.({ code: 1006 });
    await vi.advanceTimersByTimeAsync(1500);
    expect(FakeWT.instances).toBe(3);
    expect(transport.getStatus().mode).toBe("wt");
    expect(transport.getStatus().leftUdp).toBeNull();

    // Fall back to TCP again on sess-b.
    await vi.advanceTimersByTimeAsync(5500);
    expect(transport.getStatus().mode).toBe("ws");

    // 2. Phone goes away (parked between trips) without changing session token, then comes back: retries UDP.
    reachable = false;
    FakeSocket.all[FakeSocket.all.length - 1]!.onclose?.({ code: 1006 });
    await vi.advanceTimersByTimeAsync(3000);
    reachable = true;
    await vi.advanceTimersByTimeAsync(3000);
    expect(FakeWT.instances).toBeGreaterThanOrEqual(5);
    expect(transport.getStatus().mode).toBe("wt");
    expect(transport.getStatus().leftUdp).toBeNull();

    transport.disconnect();
  });
});
