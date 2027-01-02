import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  fetchCodeAccepted,
  fetchPhoneSetup,
  NO_FLAGS,
  waitForPhone,
  webSocketAuthToken,
  webSocketUrl,
  type PageFlag,
  type PhoneSetup
} from "./mode.ts";

const reply = (body: string, status = 200): typeof fetch => async () => new Response(body, { status });

describe("transport mode", () => {
  it("reads the mode selected on the phone and parses all 6 PageFlags", async () => {
    // Omitted flags (older 0.4.1 app or all flags off) -> empty set.
    expect(await fetchPhoneSetup(reply('{"transport":"ws"}'))).toEqual({
      mode: "ws",
      page: null,
      flags: NO_FLAGS,
      session: null
    });
    expect(await fetchPhoneSetup(reply('{"transport":"wt","page":"index-a.js","session":"s1"}'))).toEqual({
      mode: "wt",
      page: "index-a.js",
      flags: NO_FLAGS,
      session: "s1"
    });

    const allFlags: PageFlag[] = ["touch", "datagram_touch", "pacer", "burst_drain", "outage", "heartbeat"];
    const parsedAll = await fetchPhoneSetup(
      reply(JSON.stringify({ transport: "wt", page: "index-b.js", flags: allFlags }))
    );
    expect(parsedAll?.flags).toEqual(new Set(allFlags));

    // Unknown flags from a newer app are ignored; malformed non-array flags yield an empty set.
    expect((await fetchPhoneSetup(reply('{"transport":"wt","flags":["outage","datagram_touch","warp"]}')))?.flags).toEqual(
      new Set(["outage", "datagram_touch"])
    );
    expect((await fetchPhoneSetup(reply('{"transport":"wt","flags":"outage"}')))?.flags).toEqual(new Set());
  });

  it("returns null when the page is not served by the phone", async () => {
    expect(await fetchPhoneSetup(reply("<html>", 200))).toBeNull();
    expect(await fetchPhoneSetup(reply("null"))).toBeNull();
    expect(await fetchPhoneSetup(reply('{"transport":"ws"}', 404))).toBeNull();
    expect(await fetchPhoneSetup(async () => Promise.reject(new TypeError("offline")))).toBeNull();
  });

  it("asks the phone about the code without sending it", async () => {
    let asked = "";
    const answer = (body: string): typeof fetch => async (url) => {
      asked = String(url);
      return new Response(body);
    };
    expect(await fetchCodeAccepted("TESMAPS1", answer('{"ok":false}'))).toBe(false);
    expect(await fetchCodeAccepted("TESMAPS1", answer('{"ok":true}'))).toBe(true);
    expect(asked).not.toContain("TESMAPS1");
    expect(await fetchCodeAccepted("TESMAPS1", reply("", 404))).toBeNull();
    expect(await fetchCodeAccepted("TESMAPS1", reply("<html>"))).toBeNull();
  });

  it("builds the same auth token as the phone", () => {
    expect(webSocketAuthToken(" tesm-aps1 ")).toBe(
      "109079626ba0ba8046977db0decd7fdf299a5d35f4e04fe1f7dcbb6c5c671c73"
    );
  });

  it("uses TLS unless the page itself is plain HTTP", () => {
    expect(webSocketUrl({ protocol: "https:", host: "x.duckdns.org:8443" })).toBe("wss://x.duckdns.org:8443/ws");
    expect(webSocketUrl({ protocol: "http:", host: "localhost:8443" })).toBe("ws://localhost:8443/ws");
  });
});

describe("waitForPhone", () => {
  const SETUP: PhoneSetup = { mode: "wt", page: null, flags: NO_FLAGS };
  const after = (ms: number, value: PhoneSetup | null) =>
    new Promise<PhoneSetup | null>((done) => setTimeout(() => done(value), ms));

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
