/** Transport mode, page build version, and feature-flag discovery against the phone's local HTTP server. */

import { sha256 } from "@noble/hashes/sha2";
import { bytesToHex, utf8ToBytes } from "@noble/hashes/utils";
import { normalizeSecret } from "../crypto/cert.ts";

/** "wt" = WebTransport over UDP, "ws" = WebSocket over TCP on the page's own origin. */
export type TransportMode = "wt" | "ws";

const FETCH_TIMEOUT_MS = 2000;
/** A lost first packet is repeated by TCP only after 1 s, so a new request finds a link that is back sooner. */
const ASK_EVERY_MS = 300;

/**
 * Behavioral changes since 0.4.1 that the phone's app turns on via `transport.json`.
 * Must match `Flag.entries.filter { it.isForPage }` in `Tuning.kt` verbatim.
 * An older app omits `flags`, in which case all flags are OFF (exact 0.4.1 behavior).
 */
export type PageFlag =
  | "touch"
  | "datagram_touch"
  | "pacer"
  | "burst_drain"
  | "outage"
  | "heartbeat";

const PAGE_FLAGS: readonly PageFlag[] = [
  "touch",
  "datagram_touch",
  "pacer",
  "burst_drain",
  "outage",
  "heartbeat"
];

export const NO_FLAGS: ReadonlySet<PageFlag> = new Set();

export interface PhoneSetup {
  readonly mode: TransportMode;
  /** Version of the page that the phone serves, see `pageBuild`. Null from an older app. */
  readonly page: string | null;
  readonly flags: ReadonlySet<PageFlag>;
  /** Changes each time the phone starts a new streaming session so TCP fallbacks do not stick across trips. */
  readonly session?: string | null;
}

/**
 * Ask the phone which transport is selected in its app, which page it serves, and which flags are enabled.
 * Returns null when the page does not come from the phone (GitHub Pages, dev server) or the phone does not answer.
 */
export async function fetchPhoneSetup(fetchImpl: typeof fetch = fetch): Promise<PhoneSetup | null> {
  try {
    const resp = await fetchImpl("./transport.json", {
      cache: "no-store",
      signal: AbortSignal.timeout(FETCH_TIMEOUT_MS)
    });
    if (!resp.ok) return null;
    const setup = (await resp.json()) as {
      transport?: unknown;
      page?: unknown;
      flags?: unknown;
      session?: unknown;
    } | null;
    const mode = setup?.transport;
    if (mode !== "ws" && mode !== "wt") return null;
    const sent: readonly unknown[] = Array.isArray(setup?.flags) ? setup.flags : [];
    const parsed = sent.length === 0 ? NO_FLAGS : new Set(PAGE_FLAGS.filter((flag) => sent.includes(flag)));
    return {
      mode,
      page: typeof setup?.page === "string" ? setup.page : null,
      flags: parsed,
      session: typeof setup?.session === "string" && setup.session.length > 0 ? setup.session : null
    };
  } catch {
    return null;
  }
}

/**
 * Asks the phone again and again for up to [giveUpMs], without waiting for the earlier questions. Returns the first
 * answer, or null if none comes.
 */
export async function waitForPhone(giveUpMs: number, ask = () => fetchPhoneSetup()): Promise<PhoneSetup | null> {
  return new Promise((resolve) => {
    let settled = false;
    let asked = 0;
    const finish = (setup: PhoneSetup | null) => {
      if (settled) return;
      settled = true;
      clearInterval(timer);
      clearTimeout(end);
      resolve(setup);
    };
    const askOnce = () => {
      asked++;
      void ask().then((setup) => {
        if (setup) finish(setup);
        // A server that answers at once, but not as the phone does, gets no second question.
        else if (asked === 1 && performance.now() - startedAt < ASK_EVERY_MS) finish(null);
      });
    };
    const startedAt = performance.now();
    const timer = setInterval(askOnce, ASK_EVERY_MS);
    const end = setTimeout(() => finish(null), giveUpMs);
    askOnce();
  });
}

/**
 * Asks the phone whether the pairing code is right, because the browser does not say why a connection failed.
 * Returns null if the phone does not answer.
 */
export async function fetchCodeAccepted(secret: string, fetchImpl: typeof fetch = fetch): Promise<boolean | null> {
  try {
    const resp = await fetchImpl(`./code.json?auth=${webSocketAuthToken(secret)}`, {
      cache: "no-store",
      signal: AbortSignal.timeout(FETCH_TIMEOUT_MS)
    });
    if (!resp.ok) return null;
    const ok = ((await resp.json()) as { ok?: unknown } | null)?.ok;
    return typeof ok === "boolean" ? ok : null;
  } catch {
    return null;
  }
}

/** Proves knowledge of the pairing code without sending it. Must match `WebSocketHub.authToken`. */
export function webSocketAuthToken(secret: string): string {
  return bytesToHex(sha256(utf8ToBytes(`tesmaps-ws-auth-v1|${normalizeSecret(secret)}`)));
}

/** Plain `ws:` is only used by the desktop runner on localhost. */
export function webSocketUrl(location: { protocol: string; host: string }): string {
  return `${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws`;
}
