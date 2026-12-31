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
  let flags: string[] = [];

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
        ? Promise.resolve({ ok: true, json: () => Promise.resolve(url.includes("code") ? { ok: true } : { transport: "ws", flags }) })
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

  it.each([
    { flag: "outage", atOnce: 2 },
    { flag: "touch", atOnce: 1 }
  ])("with only '$flag' on, $atOnce connections 2.4 s after the phone is back", async ({ flag, atOnce }) => {
    flags = [flag];
    const transport = connect();
    await vi.advanceTimersByTimeAsync(5000);
    expect(transport.hasFlag("outage")).toBe(flag === "outage");
    FakeSocket.answers = false;
    phoneThere = false;
    await vi.advanceTimersByTimeAsync(3000);
    phoneThere = true;
    await vi.advanceTimersByTimeAsync(2400);
    expect(FakeSocket.all).toHaveLength(atOnce);

    // Without the flag it waits for 8 s of silence and then another second, as 0.4.1 did.
    await vi.advanceTimersByTimeAsync(6000);
    expect(FakeSocket.all.length).toBeGreaterThanOrEqual(2);
  });

  it("does not come back after another page took the stream", async () => {
    connect();
    await vi.advanceTimersByTimeAsync(1000);
    FakeSocket.all[0]!.onclose?.({ code: 4001 });
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeSocket.all).toHaveLength(1);
  });
});
