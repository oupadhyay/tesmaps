/** Outage-aware link silence/stall detector and UDP-to-TCP transport fallback chooser. */

import type { TransportMode } from "./mode.ts";

/** Video that the phone says it sent, but that does not come although the phone answers (and 0.4.1 UDP silence timeout). */
export const STALL_MS = 5000;
/** The browser suspends timers of hidden pages and sleeping computers. Time that passed then proves nothing. */
const SUSPENDED_MS = 3000;
/** TCP silence timeout without the `outage` flag (0.4.1 behavior). */
export const TCP_STALL_MS = 8000;
/** After this long without data the page asks whether the link is still there, and again at each check. */
const QUIET_MS = 500;
/** Silence for this long is an outage, or a link that no longer works. The page's own server can tell which. */
export const SILENT_MS = 1500;
/** The page's server answers, so the radio is back. If the stream stays silent for this long, it is broken. */
export const GRACE_MS = 600;
/** The phone gives up a silent connection after 20 s, so later there is nothing left to wait for. */
export const DEAD_MS = 20_000;

/**
 * Watches a link that still counts as connected, and tells an outage of the radio from a broken connection.
 *
 * In an outage nothing gets through, and a new connection would not either. The old one continues by itself when the
 * radio is back, without a new handshake and without a restart of Android Auto's video, so the page keeps it. It
 * gives the connection up only if the phone answers on the page's server and the stream is still silent.
 *
 * "No video" alone is not a stall: Android Auto sends no frames while its picture does not change. So the phone
 * reports the last frame it sent in every pong, and the link is stalled only if that frame does not arrive.
 */
export class LinkWatch {
  private lastRxAt: number;
  private lastCheckAt: number;
  private lastVideoSeq: number | null = null;
  private missingSince: number | null = null;
  private answeredAt: number | null = null;

  /** [giveUpMs]: end the connection after this much silence, without asking the phone. That is what 0.4.1 did. */
  constructor(
    now: number,
    private readonly giveUpMs = DEAD_MS
  ) {
    this.lastRxAt = now;
    this.lastCheckAt = now;
  }

  onData(now: number): void {
    this.lastRxAt = now;
    this.answeredAt = null;
  }

  /** Any part of a frame counts, because a slow link is not a stalled one. */
  onVideoData(now: number): void {
    this.onData(now);
    this.missingSince = null;
  }

  onVideoFrame(seq: number): void {
    this.lastVideoSeq = seq;
  }

  onPong(sentVideoSeq: number | undefined, now: number): void {
    if (sentVideoSeq === undefined || sentVideoSeq === this.lastVideoSeq) this.missingSince = null;
    else this.missingSince ??= now;
  }

  /** The page's server on the phone answered. */
  onPhoneAnswered(now: number): void {
    if (this.isSilent(now)) this.answeredAt ??= now;
  }

  /** True when a ping should find out whether the link is there. */
  isQuiet(now: number): boolean {
    return now - this.lastRxAt >= QUIET_MS;
  }

  /** True when the page should ask the phone's page server. */
  isSilent(now: number): boolean {
    return now - this.lastRxAt >= SILENT_MS;
  }

  /** Call a few times a second (or once a second without `outage`). Returns why the link counts as broken, or null. */
  check(now: number): string | null {
    const suspended = now - this.lastCheckAt > SUSPENDED_MS;
    this.lastCheckAt = now;
    if (suspended) {
      this.onData(now);
      this.missingSince = null;
    }
    if (this.answeredAt !== null && now - this.answeredAt >= GRACE_MS) return "went silent";
    if (now - this.lastRxAt >= this.giveUpMs) return "went silent";
    if (this.missingSince !== null && now - this.missingSince >= STALL_MS) return "video stopped arriving";
    return null;
  }
}

/** A new UDP connection that goes silent again within this time does not help. */
const RELAPSE_MS = 30_000;

/**
 * Chooses the transport for each attempt. UDP is used while it is selected and works. A connection that went silent
 * gets one new UDP connection, because after an outage that is all it needs. If that one fails too, or if video stops
 * arriving, the page moves to TCP and stays there; if TCP cannot connect either, the attempts alternate.
 */
export class TransportChooser {
  /** Null until the phone's page server has answered once. Only that page has a WebSocket endpoint. */
  private selected: TransportMode | null = null;
  private reason: string | null = null;
  private connectedAt = Number.NEGATIVE_INFINITY;
  private isSecondTry = false;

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

  /** True once the page's own server on the phone has answered, so that it can tell whether the phone is there. */
  get phoneServesPage(): boolean {
    return this.selected !== null;
  }

  onConnected(now: number): void {
    this.connectedAt = now;
  }

  /** The connection went silent although the phone is there. */
  onSilent(mode: TransportMode, reason: string, now: number): void {
    if (mode === "ws") return;
    const isRelapse = this.isSecondTry && now - this.connectedAt < RELAPSE_MS;
    this.isSecondTry = !isRelapse;
    if (isRelapse) this.onFailed(mode, reason);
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
    this.isSecondTry = false;
  }
}
