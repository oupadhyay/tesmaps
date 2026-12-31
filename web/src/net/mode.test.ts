import { describe, expect, it } from "vitest";
import { fetchCodeAccepted, fetchPhoneSetup, webSocketAuthToken, webSocketUrl } from "./mode.ts";

const reply = (body: string, status = 200): typeof fetch => async () => new Response(body, { status });

describe("transport mode", () => {
  it("reads the mode selected on the phone", async () => {
    expect(await fetchPhoneSetup(reply('{"transport":"ws"}'))).toEqual({ mode: "ws", page: null, flags: new Set() });
    expect(await fetchPhoneSetup(reply('{"transport":"wt","page":"index-a.js"}'))).toEqual({ mode: "wt", page: "index-a.js", flags: new Set() });
    // A flag that this page does not know, from a newer app, changes nothing.
    expect((await fetchPhoneSetup(reply('{"transport":"wt","flags":["outage","warp"]}')))?.flags).toEqual(new Set(["outage"]));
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
