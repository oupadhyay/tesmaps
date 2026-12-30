import { sha256 } from "@noble/hashes/sha2";
import { bytesToHex, utf8ToBytes } from "@noble/hashes/utils";
import { normalizeSecret } from "../crypto/cert.ts";

/** "wt" = WebTransport over UDP, "ws" = WebSocket over TCP on the page's own origin. */
export type TransportMode = "wt" | "ws";

const FETCH_TIMEOUT_MS = 2000;

export interface PhoneSetup {
  readonly mode: TransportMode;
  /** Version of the page that the phone serves, see `pageBuild`. Null from an older app. */
  readonly page: string | null;
}

/**
 * Ask the phone which transport is selected in its app, and which page it serves. Returns null when the page does
 * not come from the phone (GitHub Pages, dev server) or the phone does not answer.
 */
export async function fetchPhoneSetup(fetchImpl: typeof fetch = fetch): Promise<PhoneSetup | null> {
  try {
    const resp = await fetchImpl("./transport.json", {
      cache: "no-store",
      signal: AbortSignal.timeout(FETCH_TIMEOUT_MS)
    });
    if (!resp.ok) return null;
    const setup = (await resp.json()) as { transport?: unknown; page?: unknown } | null;
    const mode = setup?.transport;
    if (mode !== "ws" && mode !== "wt") return null;
    return { mode, page: typeof setup?.page === "string" ? setup.page : null };
  } catch {
    return null;
  }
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
