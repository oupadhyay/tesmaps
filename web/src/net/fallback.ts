import type { TransportMode } from "./mode.ts";

/** The page pings every 2 s, so this means at least two answers in a row are missing. */
export const STALL_MS = 5000;
/** The browser suspends timers of hidden pages and sleeping computers. Time that passed then proves nothing. */
const SUSPENDED_MS = 3000;

/**
 * Detects a UDP link that still counts as connected but no longer delivers.
 *
 * "No video" alone is not a stall: Android Auto sends no frames while its picture does not change. So the phone
 * reports the last frame it sent in every pong, and the link is stalled only if that frame does not arrive.
 */
export class LinkWatch {
  private lastRxAt: number;
  private lastCheckAt: number;
  private lastVideoSeq: number | null = null;
  private missingSince: number | null = null;

  constructor(now: number) {
    this.lastRxAt = now;
    this.lastCheckAt = now;
  }

  onData(now: number): void {
    this.lastRxAt = now;
  }

  /** Any part of a frame counts, because a slow link is not a stalled one. */
  onVideoData(now: number): void {
    this.lastRxAt = now;
    this.missingSince = null;
  }

  onVideoFrame(seq: number): void {
    this.lastVideoSeq = seq;
  }

  onPong(sentVideoSeq: number | undefined, now: number): void {
    if (sentVideoSeq === undefined || sentVideoSeq === this.lastVideoSeq) this.missingSince = null;
    else this.missingSince ??= now;
  }

  /** Call about once a second. Returns why the link counts as stalled, or null. */
  check(now: number): string | null {
    const suspended = now - this.lastCheckAt > SUSPENDED_MS;
    this.lastCheckAt = now;
    if (suspended) {
      this.lastRxAt = now;
      this.missingSince = null;
    }
    if (now - this.lastRxAt >= STALL_MS) return "went silent";
    if (this.missingSince !== null && now - this.missingSince >= STALL_MS) return "video stopped arriving";
    return null;
  }
}

/**
 * Chooses the transport for each attempt. UDP is used while it is selected and works. After a stall or a failed
 * attempt the page moves to TCP and stays there; if TCP cannot connect either, the attempts alternate.
 */
export class TransportChooser {
  /** Null until the phone's page server has answered once. Only that page has a WebSocket endpoint. */
  private selected: TransportMode | null = null;
  private reason: string | null = null;

  constructor(private readonly udpSupported: () => boolean) {}

  /** Why the page left UDP, or null. */
  get fallbackReason(): string | null {
    return this.reason;
  }

  next(selected: TransportMode | null): TransportMode {
    this.selected = selected ?? this.selected;
    if (this.selected === null) return "wt";
    return this.selected === "ws" || this.reason !== null || !this.udpSupported() ? "ws" : "wt";
  }

  /** Returns true if the next attempt uses the other transport. */
  onFailed(mode: TransportMode, reason: string): boolean {
    if (this.selected !== "wt" || !this.udpSupported()) return false;
    this.reason = mode === "wt" ? reason : null;
    return true;
  }

  /** The user asked for a new connection or picked a transport in the app, so UDP gets another chance. */
  reset(): void {
    this.reason = null;
  }
}
