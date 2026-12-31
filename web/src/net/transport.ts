import { buildWebTransportCertHashes } from "../crypto/cert.ts";
import {
  AUDIO_MAGIC,
  CTRL_TYPE_AUDIO,
  CTRL_TYPE_JSON,
  ControlStreamParser,
  decodeAudioPacket,
  decodeControlJson,
  decodeVideoPacket,
  encodeControlJson,
  encodeTouchFrame,
  encodeTouchPayload,
  VIDEO_MAGIC,
  VideoStreamParser,
  type AudioPacket,
  type ControlJsonMessage,
  type TouchAction,
  type TouchPointer,
  type VideoPacket
} from "../protocol/wire.ts";
import { DEAD_MS, LinkWatch, STALL_MS, TCP_STALL_MS, TransportChooser } from "./fallback.ts";
import { Heartbeat, HEARTBEAT_MS, isHeartbeatOn } from "./heartbeat.ts";
import {
  fetchCodeAccepted,
  fetchPhoneSetup,
  NO_FLAGS,
  waitForPhone,
  webSocketAuthToken,
  webSocketUrl,
  type PageFlag,
  type TransportMode
} from "./mode.ts";
import { buildWebTransportUrl } from "./storage.ts";

export type TransportState =
  | "disconnected"
  | "connecting"
  | "connected"
  | "reconnecting"
  | "error";

export interface TransportConfig {
  secret: string;
  host: string;
  port: number;
}

export interface TransportStatusInfo {
  state: TransportState;
  mode: TransportMode;
  url: string;
  epoch: number | null;
  certHashHex: string | null;
  detail: string;
  /** Set when only the user can continue: the phone refused the code, or another page has the stream. */
  problem: "rejected" | "replaced" | null;
  /** The page server on the phone answered before the last attempt. */
  phoneAnswered: boolean;
  /** Why the page left UDP by itself, or null. */
  leftUdp: string | null;
  rttMs: number | null;
  reconnectAttempt: number;
}

export interface TransportCallbacks {
  /** Called before each connection with the version of the phone's page. True stops the attempt: the page reloads. */
  onPageBuild: (phoneBuild: string | null) => Promise<boolean>;
  onStatusChange: (status: TransportStatusInfo) => void;
  onConnected: () => void;
  onDisconnected: (reason: string) => void;
  onControlJson: (msg: ControlJsonMessage) => void;
  onVideoPacket: (pkt: VideoPacket) => void;
  onAudioPacket: (pkt: AudioPacket) => void;
  onRttUpdate: (rttMs: number) => void;
}

/** The first new attempt starts at once. The later ones find a phone that comes back within a second. */
const RECONNECT_DELAYS_MS = [0, 500, 500, 1000] as const;
/** Without the `outage` flag. */
const OLD_RECONNECT_DELAYS_MS = [1000, 1500, 2500, 4000, 5000] as const;
/** The phone is probably off or away, so ask less often. */
const RECONNECT_SLOWLY_AFTER = 60;
const RECONNECT_SLOWLY_MS = 5000;
const PING_INTERVAL_MS = 2000;
/** Also the time between two pings while nothing arrives. */
const WATCH_INTERVAL_MS = 250;
/** Without the `outage` flag. */
const OLD_WATCH_INTERVAL_MS = 1000;
const CONNECT_TIMEOUT_MS = 8000;
/** For a new connection right after the phone answered over TCP: UDP that works needs only two round trips. */
const RECOVERY_TIMEOUT_MS = 2500;
/** How long one question to the phone's page server may take, all repetitions included. */
const ASK_PHONE_MS = 2000;
/** The phone may answer over UDP but not over TCP. So every eighth attempt goes ahead without its answer. */
const BLIND_ATTEMPT_EVERY = 8;
/** "Another page took over", as a WebSocket close code. WebTransport sends a `replaced` message instead. */
const WS_CLOSE_REPLACED = 4001;
const JSON_OPEN_BRACE = 0x7b;

export function isWebTransportSupported(): boolean {
  return typeof globalThis.WebTransport === "function";
}

export class TesmapsTransport {
  private readonly callbacks: TransportCallbacks;
  private config: TransportConfig | null = null;
  private transport: WebTransportInstance | null = null;
  private socket: WebSocket | null = null;
  private connectTimer: number | null = null;
  private mode: TransportMode = "wt";
  private readonly chooser = new TransportChooser(isWebTransportSupported);
  private linkWatch: LinkWatch | null = null;
  private watchTimer: number | null = null;
  private isAskingPhone = false;
  /** What the phone has turned on. Kept while it does not answer. */
  private flags: ReadonlySet<PageFlag> = NO_FLAGS;
  private heartbeat: Heartbeat | null = null;
  private controlWriter: WritableStreamDefaultWriter<Uint8Array> | null = null;
  private generation = 0;
  private autoReconnect = false;
  private reconnectAttempt = 0;
  private reconnectTimer: number | null = null;
  private pingTimer: number | null = null;
  private pingSeq = 0;
  private readonly pendingPings = new Map<number, number>();

  private status: TransportStatusInfo = {
    state: "disconnected",
    mode: "wt",
    url: "",
    epoch: null,
    certHashHex: null,
    detail: "Idle",
    problem: null,
    phoneAnswered: false,
    leftUdp: null,
    rttMs: null,
    reconnectAttempt: 0
  };

  constructor(callbacks: TransportCallbacks) {
    this.callbacks = callbacks;
  }

  getStatus(): TransportStatusInfo {
    return { ...this.status };
  }

  isConnected(): boolean {
    return this.status.state === "connected" && (this.controlWriter !== null || this.socket !== null);
  }

  hasFlag(flag: PageFlag): boolean {
    return this.flags.has(flag);
  }

  /** Milliseconds between two heartbeats now, or 0. For the telemetry. */
  get heartbeatMs(): number {
    return this.heartbeat !== null && isHeartbeatOn(Date.now()) ? HEARTBEAT_MS : 0;
  }

  connect(config: TransportConfig): void {
    this.config = { ...config };
    this.reconnect();
  }

  /** Starts over with the selected transport, also after a fallback. */
  reconnect(): void {
    if (!this.config) return;
    this.chooser.reset();
    this.autoReconnect = true;
    this.reconnectAttempt = 0;
    this.clearReconnectTimer();
    this.emitStatus({ state: "connecting", detail: "Connecting", problem: null, reconnectAttempt: 0 });
    void this.openConnection();
  }

  disconnect(reason = "Disconnected"): void {
    this.autoReconnect = false;
    this.reconnectAttempt = 0;
    this.clearReconnectTimer();
    this.teardownActiveSession();
    this.emitStatus({
      state: "disconnected",
      detail: reason,
      problem: null,
      rttMs: null,
      reconnectAttempt: 0
    });
    this.callbacks.onDisconnected(reason);
  }

  /** Trigger immediate retry if currently waiting on reconnect timer (e.g., on visibility/online). */
  nudgeReconnect(): void {
    if (this.hasFlag("outage") && this.isConnected()) this.sendPing();
    if (this.autoReconnect && this.status.state === "reconnecting" && this.config) {
      this.clearReconnectTimer();
      void this.openConnection();
    }
  }

  sendJson(msg: ControlJsonMessage): boolean {
    if (this.socket) return this.sendOnSocket(new TextEncoder().encode(JSON.stringify(msg)));
    if (!this.controlWriter) return false;
    const bytes = encodeControlJson(msg);
    this.enqueueControlWrite(bytes);
    return true;
  }

  sendTouch(
    action: TouchAction,
    actionIndex: number,
    pointers: readonly TouchPointer[]
  ): boolean {
    if (pointers.length === 0) return false;
    if (this.socket) return this.sendOnSocket(encodeTouchPayload(action, actionIndex, pointers));
    if (!this.controlWriter) return false;
    const bytes = encodeTouchFrame(action, actionIndex, pointers);
    this.enqueueControlWrite(bytes);
    return true;
  }

  private sendOnSocket(payload: Uint8Array): boolean {
    if (this.socket?.readyState !== WebSocket.OPEN) return false;
    this.socket.send(payload as Uint8Array<ArrayBuffer>);
    return true;
  }

  private enqueueControlWrite(bytes: Uint8Array): void {
    // The stream keeps the order of the writes by itself. Its session reports a closed stream.
    this.controlWriter?.write(bytes).catch(() => {});
  }

  private async openConnection(): Promise<void> {
    this.teardownActiveSession();
    const gen = ++this.generation;
    const cfg = this.config;
    if (!cfg || !cfg.secret.trim()) {
      this.emitStatus({
        state: "error",
        detail: "Pairing code required"
      });
      return;
    }

    // Asked before every attempt, so a switch in the phone app also reaches a client that lost its link.
    const setup = await (this.hasFlag("outage") ? waitForPhone(ASK_PHONE_MS) : fetchPhoneSetup());
    if (gen !== this.generation) return;
    if (setup) this.flags = setup.flags;
    const isBlind = !this.hasFlag("outage") || this.reconnectAttempt % BLIND_ATTEMPT_EVERY === 0;
    if (!setup && this.chooser.phoneServesPage && this.reconnectAttempt > 0 && !isBlind) {
      this.handleSessionEnded(gen, "The phone does not answer");
      return;
    }
    if (await this.callbacks.onPageBuild(setup?.page ?? null)) return;
    if (gen !== this.generation) return;
    const selected = setup?.mode ?? null;
    this.mode = this.chooser.next(selected);
    this.status = { ...this.status, phoneAnswered: selected !== null, leftUdp: this.chooser.fallbackReason };

    if (this.mode === "ws") {
      this.openWebSocket(gen, cfg);
    } else {
      await this.openWebTransport(gen, cfg);
    }
  }

  private startConnectTimer(gen: number): void {
    this.clearConnectTimer();
    const isRecovery = this.hasFlag("outage") && this.reconnectAttempt > 0 && this.status.phoneAnswered;
    this.connectTimer = window.setTimeout(
      () => this.handleConnectFailed(gen, "Connection timed out"),
      isRecovery ? RECOVERY_TIMEOUT_MS : CONNECT_TIMEOUT_MS
    );
  }

  private openWebSocket(gen: number, cfg: TransportConfig): void {
    const url = webSocketUrl(window.location);
    const cause = this.chooser.fallbackReason ? ` (UDP: ${this.chooser.fallbackReason})` : "";
    this.emitStatus({
      state: this.reconnectAttempt > 0 ? "reconnecting" : "connecting",
      mode: "ws",
      url,
      epoch: null,
      certHashHex: null,
      detail:
        this.reconnectAttempt > 0
          ? `Reconnecting over TCP (attempt ${this.reconnectAttempt})...${cause}`
          : `Connecting over TCP to ${window.location.host}...${cause}`,
      rttMs: null,
      reconnectAttempt: this.reconnectAttempt
    });

    const socket = new WebSocket(`${url}?auth=${webSocketAuthToken(cfg.secret)}`);
    socket.binaryType = "arraybuffer";
    this.socket = socket;
    this.startConnectTimer(gen);
    let opened = false;

    socket.onopen = () => {
      if (gen !== this.generation) return;
      opened = true;
      this.clearConnectTimer();
      this.reconnectAttempt = 0;
      this.emitStatus({
        state: "connected",
        detail: `Connected over TCP (${window.location.host})${cause}`,
        reconnectAttempt: 0
      });
      this.startPingLoop(gen);
      this.startLinkWatch(gen);
      this.callbacks.onConnected();
    };
    socket.onmessage = (event: MessageEvent<ArrayBuffer>) => {
      if (gen !== this.generation) return;
      this.linkWatch?.onData(performance.now());
      this.handleSocketPayload(new Uint8Array(event.data));
    };
    // The browser hides why a WebSocket failed; onclose always follows onerror.
    socket.onclose = (event) => {
      if (event.code === WS_CLOSE_REPLACED) this.handleReplaced(gen);
      else if (opened) this.handleSessionEnded(gen, "TCP connection closed");
      else this.handleConnectFailed(gen, `TCP connection refused${cause}`);
    };
  }

  private handleSocketPayload(payload: Uint8Array): void {
    try {
      if (payload[0] === VIDEO_MAGIC) this.callbacks.onVideoPacket(decodeVideoPacket(payload));
      else if (payload[0] === AUDIO_MAGIC) this.callbacks.onAudioPacket(decodeAudioPacket(payload));
      else if (payload[0] === JSON_OPEN_BRACE) this.handleControlMessage(decodeControlJson(payload));
    } catch {
      // Ignore malformed packets
    }
  }

  private async openWebTransport(gen: number, cfg: TransportConfig): Promise<void> {
    if (!isWebTransportSupported()) {
      this.autoReconnect = false;
      this.emitStatus({
        state: "error",
        detail: "WebTransport API unavailable (requires HTTPS SecureContext + Chromium 97+)"
      });
      return;
    }

    const url = buildWebTransportUrl(cfg.host, cfg.port);
    let certBundle: ReturnType<typeof buildWebTransportCertHashes>;
    try {
      certBundle = buildWebTransportCertHashes(cfg.secret, cfg.host);
    } catch (err) {
      this.autoReconnect = false;
      this.emitStatus({
        state: "error",
        url,
        detail: err instanceof Error ? err.message : "Invalid host or pairing code"
      });
      return;
    }

    this.emitStatus({
      state: this.reconnectAttempt > 0 ? "reconnecting" : "connecting",
      mode: "wt",
      url,
      epoch: certBundle.epoch,
      certHashHex: certBundle.current.sha256Hex,
      detail:
        this.reconnectAttempt > 0
          ? `Reconnecting (attempt ${this.reconnectAttempt})...`
          : `Connecting to ${cfg.host}:${cfg.port}...`,
      rttMs: null,
      reconnectAttempt: this.reconnectAttempt
    });

    const WT = globalThis.WebTransport!;
    let wt: WebTransportInstance;
    try {
      wt = new WT(url, {
        serverCertificateHashes: certBundle.hashes,
        congestionControl: "low-latency"
      });
    } catch (err) {
      this.handleConnectFailed(
        gen,
        err instanceof Error ? err.message : "WebTransport construction failed"
      );
      return;
    }

    this.transport = wt;
    this.startConnectTimer(gen);

    try {
      await wt.ready;
      if (gen !== this.generation) {
        safeCloseTransport(wt);
        return;
      }

      const bidi = await wt.createBidirectionalStream();
      if (gen !== this.generation) {
        safeCloseTransport(wt);
        return;
      }

      this.clearConnectTimer();
      this.controlWriter = bidi.writable.getWriter();
      this.reconnectAttempt = 0;
      this.chooser.onConnected(performance.now());

      this.emitStatus({
        state: "connected",
        url,
        epoch: certBundle.epoch,
        certHashHex: certBundle.current.sha256Hex,
        detail: `Connected (${cfg.host}:${cfg.port})`,
        reconnectAttempt: 0
      });

      this.startPingLoop(gen);
      this.startLinkWatch(gen);
      if (this.hasFlag("heartbeat")) this.heartbeat = Heartbeat.start(wt.datagrams);
      this.callbacks.onConnected();

      void this.readControlStream(gen, bidi.readable);
      void this.acceptIncomingUniStreams(gen, wt.incomingUnidirectionalStreams);

      void wt.closed
        .then((info) => {
          const reason = info?.reason ? `Closed: ${info.reason}` : "Session closed";
          this.handleSessionEnded(gen, reason);
        })
        .catch((err: unknown) => {
          const msg = err instanceof Error ? err.message : "WebTransport closed with error";
          this.handleSessionEnded(gen, msg);
        });
    } catch (err) {
      const msg = err instanceof Error ? err.message : "WebTransport handshake failed";
      this.handleConnectFailed(gen, msg);
    }
  }

  private async readControlStream(
    gen: number,
    readable: ReadableStream<Uint8Array>
  ): Promise<void> {
    const reader = readable.getReader();
    const parser = new ControlStreamParser();
    try {
      while (gen === this.generation) {
        const { value, done } = await reader.read();
        if (done) break;
        if (!value || value.byteLength === 0) continue;
        if (gen === this.generation) this.linkWatch?.onData(performance.now());
        parser.push(value, (frame) => {
          if (gen !== this.generation) return;
          if (frame.msgType === CTRL_TYPE_JSON) {
            try {
              const msg = decodeControlJson(frame.payload);
              this.handleControlMessage(msg);
            } catch {
              // Ignore malformed JSON control packets
            }
          } else if (frame.msgType === CTRL_TYPE_AUDIO) {
            try {
              const audioPkt = decodeAudioPacket(frame.payload);
              this.callbacks.onAudioPacket(audioPkt);
            } catch {
              // Ignore malformed audio packets
            }
          }
        });
      }
    } catch (err) {
      if (gen === this.generation) {
        const msg = err instanceof Error ? err.message : "Control stream read error";
        this.handleSessionEnded(gen, msg);
      }
    } finally {
      try {
        reader.releaseLock();
      } catch {
        // Ignore release errors
      }
    }
  }

  private handleControlMessage(msg: ControlJsonMessage): void {
    if (msg.type === "pong" && typeof msg.seq === "number") {
      // Over TCP everything comes in order, so a pong proves that the video before it has arrived.
      const sentVideoSeq = this.mode === "wt" && typeof msg.videoSeq === "number" ? msg.videoSeq : undefined;
      this.linkWatch?.onPong(sentVideoSeq, performance.now());
      const sentAt = this.pendingPings.get(msg.seq);
      if (sentAt !== undefined) {
        this.pendingPings.delete(msg.seq);
        const rtt = Math.max(0, Math.round((performance.now() - sentAt) * 10) / 10);
        this.status = { ...this.status, rttMs: rtt };
        this.callbacks.onRttUpdate(rtt);
      }
      return;
    }

    if (msg.type === "ping" && typeof msg.seq === "number") {
      this.sendJson({
        type: "pong",
        seq: msg.seq,
        clientTsMs: typeof msg.clientTsMs === "number" ? msg.clientTsMs : Date.now()
      });
      return;
    }

    if (msg.type === "replaced") {
      this.handleReplaced(this.generation);
      return;
    }

    if (msg.type === "config" && (msg.transport === "ws" || msg.transport === "wt") && msg.transport !== this.mode) {
      this.reconnect();
      return;
    }

    this.callbacks.onControlJson(msg);
  }

  private async acceptIncomingUniStreams(
    gen: number,
    streams: ReadableStream<ReadableStream<Uint8Array>>
  ): Promise<void> {
    const reader = streams.getReader();
    try {
      while (gen === this.generation) {
        const { value: uniStream, done } = await reader.read();
        if (done) break;
        if (!uniStream) continue;
        void this.readUniStream(gen, uniStream);
      }
    } catch {
      // Closed session handles cleanup
    } finally {
      try {
        reader.releaseLock();
      } catch {
        // Ignore
      }
    }
  }

  private async readUniStream(
    gen: number,
    readable: ReadableStream<Uint8Array>
  ): Promise<void> {
    const reader = readable.getReader();
    const parser = new VideoStreamParser();
    try {
      while (gen === this.generation) {
        const { value, done } = await reader.read();
        if (done) break;
        if (!value || value.byteLength === 0) continue;
        if (gen === this.generation) this.linkWatch?.onVideoData(performance.now());
        parser.push(value, (payload) => {
          if (gen !== this.generation || payload.byteLength === 0) return;
          const magic = payload[0];
          if (magic === VIDEO_MAGIC) {
            try {
              const packet = decodeVideoPacket(payload);
              this.linkWatch?.onVideoFrame(packet.seq);
              this.callbacks.onVideoPacket(packet);
            } catch {
              // Ignore malformed video frame
            }
          } else if (magic === AUDIO_MAGIC) {
            // Defensive fallback if a server ever routes audio over uni stream
            try {
              this.callbacks.onAudioPacket(decodeAudioPacket(payload));
            } catch {
              // Ignore
            }
          }
        });
      }
    } catch {
      // Stream reset or transport closed
    } finally {
      try {
        reader.releaseLock();
      } catch {
        // Ignore
      }
    }
  }

  private startPingLoop(gen: number): void {
    this.clearPingTimer();
    this.pendingPings.clear();
    this.sendPing();
    this.pingTimer = window.setInterval(() => {
      if (gen === this.generation && this.isConnected()) this.sendPing();
    }, PING_INTERVAL_MS);
  }

  private sendPing(): void {
    const seq = ++this.pingSeq;
    this.pendingPings.set(seq, performance.now());
    if (this.pendingPings.size > 16) {
      const oldest = this.pendingPings.keys().next().value;
      if (oldest !== undefined) this.pendingPings.delete(oldest);
    }
    this.sendJson({ type: "ping", seq, clientTsMs: Date.now() });
  }

  private startLinkWatch(gen: number): void {
    const isPatient = this.hasFlag("outage");
    const watch = new LinkWatch(performance.now(), isPatient ? DEAD_MS : this.mode === "wt" ? STALL_MS : TCP_STALL_MS);
    this.linkWatch = watch;
    this.watchTimer = window.setInterval(() => {
      if (gen !== this.generation) return;
      const now = performance.now();
      const stall = watch.check(now);
      if (stall) return this.handleStall(gen, stall);
      if (!isPatient) return;
      // The answer to one of these brings the stream back as soon as the radio is back: the phone sees that packets
      // arrive again, and need not wait for its own next attempt.
      if (watch.isQuiet(now)) this.sendPing();
      if (watch.isSilent(now)) void this.askPhone(watch);
    }, isPatient ? WATCH_INTERVAL_MS : OLD_WATCH_INTERVAL_MS);
  }

  private async askPhone(watch: LinkWatch): Promise<void> {
    if (this.isAskingPhone) return;
    this.isAskingPhone = true;
    const setup = await waitForPhone(ASK_PHONE_MS);
    this.isAskingPhone = false;
    if (setup) watch.onPhoneAnswered(performance.now());
  }

  private handleStall(gen: number, reason: string): void {
    if (this.mode === "wt" && (reason !== "went silent" || !this.hasFlag("outage"))) return this.handleConnectFailed(gen, reason);
    // The phone is there, so a new connection works at once, while this one would still wait for its next attempt.
    this.chooser.onSilent(this.mode, reason, performance.now());
    this.handleSessionEnded(gen, reason);
  }

  /** The transport itself does not work here, unlike a session that worked and was closed. */
  private handleConnectFailed(gen: number, reason: string): void {
    if (gen !== this.generation) return;
    // Without an answer from the phone, a failed attempt says nothing about the transport.
    const isOutage = this.hasFlag("outage") && this.chooser.phoneServesPage && this.status.state !== "connected" && !this.status.phoneAnswered;
    const leavesUdp = !isOutage && this.chooser.onFailed(this.mode, reason) && this.mode === "wt";
    this.handleSessionEnded(gen, reason, leavesUdp ? 0 : undefined);
    void this.checkCode();
  }

  private async checkCode(): Promise<void> {
    const config = this.config;
    if (!config || (await fetchCodeAccepted(config.secret)) !== false) return;
    if (this.config !== config || !this.autoReconnect) return;
    this.autoReconnect = false;
    this.clearReconnectTimer();
    this.generation++;
    this.teardownActiveSession();
    this.emitStatus({ state: "error", detail: "The phone refused the code", problem: "rejected", rttMs: null });
  }

  /** Another page has the stream. Reconnecting would take it back, and the two pages would alternate forever. */
  private handleReplaced(gen: number): void {
    if (gen !== this.generation) return;
    this.autoReconnect = false;
    this.status = { ...this.status, problem: "replaced" };
    this.handleSessionEnded(gen, "Another page took over the stream");
  }

  private handleSessionEnded(gen: number, reason: string, retryMs?: number): void {
    if (gen !== this.generation) return;
    this.generation++; // Closing the session makes more of its promises settle; only the first reason counts.
    this.teardownActiveSession();
    this.callbacks.onDisconnected(reason);

    if (!this.autoReconnect || !this.config) {
      this.emitStatus({
        state: "disconnected",
        detail: reason,
        rttMs: null
      });
      return;
    }

    this.reconnectAttempt += 1;
    const delays = this.hasFlag("outage") ? RECONNECT_DELAYS_MS : OLD_RECONNECT_DELAYS_MS;
    const delayIdx = Math.min(this.reconnectAttempt - 1, delays.length - 1);
    const usualMs = this.reconnectAttempt > RECONNECT_SLOWLY_AFTER ? RECONNECT_SLOWLY_MS : delays[delayIdx]!;
    const delayMs = retryMs ?? usualMs;

    this.emitStatus({
      state: "reconnecting",
      detail: retryMs === 0 ? `UDP: ${reason}; trying TCP` : delayMs === 0 ? `${reason}; reconnecting` : `${reason}; retrying in ${(delayMs / 1000).toFixed(1)}s`,
      rttMs: null,
      reconnectAttempt: this.reconnectAttempt
    });

    this.clearReconnectTimer();
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null;
      if (this.autoReconnect && this.config) {
        void this.openConnection();
      }
    }, delayMs);
  }

  private teardownActiveSession(): void {
    this.clearPingTimer();
    if (this.watchTimer !== null) window.clearInterval(this.watchTimer);
    this.watchTimer = null;
    this.linkWatch = null;
    this.heartbeat?.stop();
    this.heartbeat = null;
    this.clearConnectTimer();
    this.pendingPings.clear();
    if (this.socket) {
      this.socket.onclose = null;
      this.socket.close();
      this.socket = null;
    }
    if (this.controlWriter) {
      try {
        this.controlWriter.releaseLock();
      } catch {
        // Ignore
      }
      this.controlWriter = null;
    }
    if (this.transport) {
      safeCloseTransport(this.transport);
      this.transport = null;
    }
  }

  private clearPingTimer(): void {
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
  }

  private clearConnectTimer(): void {
    if (this.connectTimer !== null) {
      window.clearTimeout(this.connectTimer);
      this.connectTimer = null;
    }
  }

  private clearReconnectTimer(): void {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private emitStatus(patch: Partial<TransportStatusInfo>): void {
    this.status = { ...this.status, ...patch };
    this.callbacks.onStatusChange(this.getStatus());
  }
}

function safeCloseTransport(wt: WebTransportInstance): void {
  try {
    wt.close();
  } catch {
    // Ignore close errors
  }
}
