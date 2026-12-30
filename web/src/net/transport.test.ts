import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { TesmapsTransport } from "./transport.ts";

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
    if (msg.type === "ping" && FakeSocket.answers) setTimeout(() => this.onmessage({ data: text({ type: "pong", seq: msg.seq, videoSeq: 7 }) }), 10);
  }
  close(): void {
    this.readyState = 3;
  }
}

describe("TesmapsTransport over TCP", () => {
  let phoneThere = true;

  beforeEach(() => {
    vi.useFakeTimers();
    phoneThere = true;
    FakeSocket.all = [];
    FakeSocket.answers = true;
    vi.stubGlobal("window", globalThis);
    vi.stubGlobal("location", { protocol: "http:", host: "phone" });
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.stubGlobal("fetch", (url: string) =>
      phoneThere
        ? Promise.resolve({ ok: true, json: () => Promise.resolve(url.includes("code") ? { ok: true } : { transport: "ws" }) })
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
  });

  it("opens a new connection within a second when the phone is back but the old one is silent", async () => {
    connect();
    await vi.advanceTimersByTimeAsync(5000);
    FakeSocket.answers = false;
    phoneThere = false;
    await vi.advanceTimersByTimeAsync(8000);
    expect(FakeSocket.all).toHaveLength(1);

    phoneThere = true;
    await vi.advanceTimersByTimeAsync(1400);
    expect(FakeSocket.all).toHaveLength(2);
  });

  it("does not come back after another page took the stream", async () => {
    connect();
    await vi.advanceTimersByTimeAsync(1000);
    FakeSocket.all[0]!.onclose?.({ code: 4001 });
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeSocket.all).toHaveLength(1);
  });
});
