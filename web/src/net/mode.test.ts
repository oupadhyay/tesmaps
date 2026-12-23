import { describe, expect, it } from "vitest";
import { fetchTransportMode, webSocketAuthToken, webSocketUrl } from "./mode.ts";

const reply = (body: string, status = 200): typeof fetch => async () => new Response(body, { status });

describe("transport mode", () => {
  it("reads the mode selected on the phone", async () => {
    expect(await fetchTransportMode(reply('{"transport":"ws"}'))).toBe("ws");
    expect(await fetchTransportMode(reply('{"transport":"wt"}'))).toBe("wt");
  });

  it("returns null when the page is not served by the phone", async () => {
    expect(await fetchTransportMode(reply("<html>", 200))).toBeNull();
    expect(await fetchTransportMode(reply("null"))).toBeNull();
    expect(await fetchTransportMode(reply('{"transport":"ws"}', 404))).toBeNull();
    expect(await fetchTransportMode(async () => Promise.reject(new TypeError("offline")))).toBeNull();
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
