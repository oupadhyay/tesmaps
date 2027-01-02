export const CTRL_TYPE_JSON = 0x01;
export const CTRL_TYPE_AUDIO = 0x02;
export const CTRL_TYPE_TOUCH = 0x10;

export const VIDEO_MAGIC = 0x01;
export const VIDEO_FLAG_KEYFRAME = 0x01;
export const VIDEO_FLAG_SPS_PPS_ONLY = 0x02;

export const AUDIO_MAGIC = 0x02;
export const AUDIO_STREAM_MEDIA = 1;
export const AUDIO_STREAM_SPEECH = 2;
export const AUDIO_STREAM_SYSTEM = 3;
export const AUDIO_CODEC_PCM_S16LE = 0;
export const AUDIO_FLAG_DUCK = 0x01;
export const AUDIO_FLAG_END = 0x02;
export const AUDIO_FLAG_STEREO = 0x04;

export const TOUCH_MAGIC = 0x10;
export const TOUCH_ACTION_DOWN = 0;
export const TOUCH_ACTION_UP = 1;
export const TOUCH_ACTION_MOVE = 2;
export const TOUCH_ACTION_PDOWN = 3;
export const TOUCH_ACTION_PUP = 4;
export const TOUCH_ACTION_CANCEL = 5;
export const MAX_TOUCH_POINTERS = 5;

export const MAX_CONTROL_PAYLOAD_BYTES = 4 * 1024 * 1024;
export const MAX_VIDEO_FRAME_BYTES = 8 * 1024 * 1024;

export type AudioMode = "hfp" | "web" | "bt";
export type VideoPreset = "1080p60" | "720p60" | "720p30";
export type ThemeMode = "dark" | "light";

export function isVideoPreset(value: unknown): value is VideoPreset {
  return value === "1080p60" || value === "720p60" || value === "720p30";
}

export type TouchAction =
  | typeof TOUCH_ACTION_DOWN
  | typeof TOUCH_ACTION_UP
  | typeof TOUCH_ACTION_MOVE
  | typeof TOUCH_ACTION_PDOWN
  | typeof TOUCH_ACTION_PUP
  | typeof TOUCH_ACTION_CANCEL;

export interface TouchPointer {
  readonly pointerId: number;
  readonly xNorm: number; // 0..65535
  readonly yNorm: number; // 0..65535
}

export interface TouchPacket {
  readonly action: TouchAction;
  readonly actionIndex: number;
  readonly pointers: readonly TouchPointer[];
}

export interface VideoPacket {
  readonly flags: number;
  readonly isKeyframe: boolean;
  readonly isSpsPpsOnly: boolean;
  readonly seq: number;
  readonly timestampUs: bigint;
  /** Exact microsecond timestamp as a JS number (exact up to 2^53 - 1, ~285 years). */
  readonly timestampUsNumber?: number;
  /** Timestamp in milliseconds computed directly without BigInt allocation. */
  readonly timestampMs?: number;
  readonly width: number;
  readonly height: number;
  readonly data: Uint8Array;
}

export interface AudioPacket {
  readonly streamId: number;
  readonly codec: number;
  readonly flags: number;
  readonly duck: boolean;
  readonly end: boolean;
  readonly stereo: boolean;
  readonly sampleRate: number;
  readonly timestampUs: bigint;
  /** Owned 16-bit LE PCM samples ready for zero-copy MessagePort transfer. */
  readonly pcm: Int16Array<ArrayBuffer>;
}

export interface ControlFrame {
  readonly msgType: number;
  readonly payload: Uint8Array;
}

export type SmokeCommandName =
  | "webaudio_test"
  | "hfp_test"
  | "mic_sco_test"
  | "mic_phone_test"
  | "set_video";

export interface ControlJsonBase {
  readonly type: string;
  readonly [key: string]: unknown;
}

export interface HelloControlMessage extends ControlJsonBase {
  readonly type: "hello";
  readonly version: number;
  readonly client: string;
  readonly userAgent: string;
  readonly width: number;
  readonly height: number;
  readonly dpr: number;
  readonly audioMode: AudioMode;
  readonly videoPreset: VideoPreset;
  readonly nightMode: boolean;
  readonly webCodecs: boolean;
  readonly webTransport: boolean;
}

export interface Viewport {
  readonly width: number;
  readonly height: number;
  /** Display devicePixelRatio when known, so the phone can fit 1080p to actual screen pixels. */
  readonly dpr?: number;
}

export interface ConfigControlMessage extends ControlJsonBase {
  readonly type: "config";
  readonly audioMode?: AudioMode;
  /** From the phone: a choice made in its app, or the answer to one made here. */
  readonly videoPreset?: VideoPreset;
  readonly width?: number;
  readonly height?: number;
  readonly fps?: number;
  readonly nightMode?: boolean;
  /** Room for the picture on the page. The phone asks Android Auto for this shape. */
  readonly viewport?: Viewport;
  /** Sent by the phone when the transport is switched in its app. */
  readonly transport?: "wt" | "ws";
}

/** Sent by the phone. [thermal] is Android's status, 0 (cool) to 6. */
export interface PhoneStatusMessage extends ControlJsonBase {
  readonly type: "phone_status";
  readonly thermal: number;
}

export interface IdrRequestMessage extends ControlJsonBase {
  readonly type: "idr_request";
  readonly reason?: string;
  readonly tsMs: number;
}

export interface PingControlMessage extends ControlJsonBase {
  readonly type: "ping";
  readonly seq: number;
  readonly clientTsMs: number;
}

export interface PongControlMessage extends ControlJsonBase {
  readonly type: "pong";
  readonly seq: number;
  readonly clientTsMs: number;
  readonly serverTsMs?: number;
  /** Sequence number of the last video frame the phone sent on this link. */
  readonly videoSeq?: number;
}

export interface TelemetryControlMessage extends ControlJsonBase {
  readonly type: "telemetry";
  readonly tsMs: number;
  readonly linkDetail?: string;
  readonly rttMs: number | null;
  readonly rxFps: number;
  readonly renderFps: number;
  readonly decodeQueueSize: number;
  readonly droppedFrames: number;
  readonly videoWidth: number;
  readonly videoHeight: number;
  readonly renderer: string;
  readonly audioMode: AudioMode;
  readonly audioState: string;
  readonly audioBufferMs: number;
  readonly audioUnderruns: number;
  readonly visibilityState: string;
  readonly mark?: string;
}

export interface SmokeCmdControlMessage extends ControlJsonBase {
  readonly type: "smoke_cmd";
  readonly cmd: SmokeCommandName;
  readonly width?: number;
  readonly height?: number;
  readonly fps?: number;
  readonly streamId?: number;
  readonly durationMs?: number;
}

export interface SmokeEventControlMessage extends ControlJsonBase {
  readonly type: "smoke_event";
  readonly event?: string;
  readonly cmd?: string;
  readonly status?: string;
  readonly detail?: string;
  readonly scoSetupMs?: number;
  readonly rmsDb?: number;
  readonly peakDb?: number;
  readonly micStartupMs?: number;
  readonly error?: string;
}

export type ControlJsonMessage =
  | HelloControlMessage
  | ConfigControlMessage
  | PhoneStatusMessage
  | IdrRequestMessage
  | PingControlMessage
  | PongControlMessage
  | TelemetryControlMessage
  | SmokeCmdControlMessage
  | SmokeEventControlMessage
  | ControlJsonBase;

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();
const TWO_POW_32 = 4_294_967_296;

export function videoPresetDimensions(preset: VideoPreset): {
  width: number;
  height: number;
  fps: number;
} {
  if (preset === "720p30") return { width: 1280, height: 720, fps: 30 };
  if (preset === "720p60") return { width: 1280, height: 720, fps: 60 };
  return { width: 1920, height: 1080, fps: 60 };
}

/** Encode a Control Bidi Stream frame: `[msgType: u8][len: u32 LE][payload]`. */
export function encodeControlFrame(msgType: number, payload: Uint8Array): Uint8Array {
  const len = payload.byteLength;
  const out = new Uint8Array(5 + len);
  out[0] = msgType & 0xff;
  out[1] = len & 0xff;
  out[2] = (len >>> 8) & 0xff;
  out[3] = (len >>> 16) & 0xff;
  out[4] = (len >>> 24) & 0xff;
  out.set(payload, 5);
  return out;
}

/** Encode a UTF-8 JSON message for the Control Bidi Stream (`msgType = 0x01`). */
export function encodeControlJson(msg: ControlJsonMessage): Uint8Array {
  const jsonBytes = textEncoder.encode(JSON.stringify(msg));
  return encodeControlFrame(CTRL_TYPE_JSON, jsonBytes);
}

/** Decode a UTF-8 JSON payload from a `0x01` Control Bidi frame. */
export function decodeControlJson(payload: Uint8Array): ControlJsonMessage {
  const parsed: unknown = JSON.parse(textDecoder.decode(payload));
  if (typeof parsed !== "object" || parsed === null || typeof (parsed as { type?: unknown }).type !== "string") {
    throw new Error("Control JSON message must be an object with string 'type'");
  }
  return parsed as ControlJsonMessage;
}

function clampU16(v: number): number {
  if (!Number.isFinite(v)) return 0;
  return Math.max(0, Math.min(65535, Math.round(v)));
}

/**
 * Encode the binary Multi-Touch payload (`[0]=0x10, [1]=action, [2]=actionIndex, [3]=pointerCount`
 * + 8B LE per pointer: `u16 pointerId, u16 xNorm, u16 yNorm, u16 reserved`).
 */
export function encodeTouchPayload(
  action: TouchAction,
  actionIndex: number,
  pointers: readonly TouchPointer[]
): Uint8Array {
  const count = Math.min(pointers.length, MAX_TOUCH_POINTERS);
  if (count < 1) {
    throw new RangeError("Touch packet requires at least 1 pointer");
  }
  const out = new Uint8Array(4 + count * 8);
  out[0] = TOUCH_MAGIC;
  out[1] = action & 0xff;
  out[2] = Math.min(actionIndex, count - 1) & 0xff;
  out[3] = count & 0xff;
  for (let i = 0; i < count; i++) {
    const p = pointers[i]!;
    const base = 4 + i * 8;
    const pointerId = clampU16(p.pointerId);
    const xNorm = clampU16(p.xNorm);
    const yNorm = clampU16(p.yNorm);
    out[base] = pointerId & 0xff;
    out[base + 1] = (pointerId >>> 8) & 0xff;
    out[base + 2] = xNorm & 0xff;
    out[base + 3] = (xNorm >>> 8) & 0xff;
    out[base + 4] = yNorm & 0xff;
    out[base + 5] = (yNorm >>> 8) & 0xff;
  }
  return out;
}

/** Encode a Control Bidi Stream `0x10` multi-touch frame. */
export function encodeTouchFrame(
  action: TouchAction,
  actionIndex: number,
  pointers: readonly TouchPointer[]
): Uint8Array {
  return encodeControlFrame(CTRL_TYPE_TOUCH, encodeTouchPayload(action, actionIndex, pointers));
}

/** Decode a binary Multi-Touch payload (`0x10`). */
export function decodeTouchPacket(payload: Uint8Array): TouchPacket {
  if (payload.byteLength < 12) {
    throw new Error(`Touch payload too short: ${payload.byteLength}`);
  }
  if (payload[0] !== TOUCH_MAGIC) {
    throw new Error(`Invalid touch magic: 0x${payload[0]!.toString(16)}`);
  }
  const action = payload[1]! as TouchAction;
  const actionIndex = payload[2]!;
  const pointerCount = payload[3]!;
  if (pointerCount < 1 || pointerCount > MAX_TOUCH_POINTERS) {
    throw new Error(`Invalid pointerCount: ${pointerCount}`);
  }
  const expectedLen = 4 + pointerCount * 8;
  if (payload.byteLength < expectedLen) {
    throw new Error(`Truncated touch payload: got ${payload.byteLength}, expected ${expectedLen}`);
  }
  const pointers: TouchPointer[] = new Array(pointerCount);
  for (let i = 0; i < pointerCount; i++) {
    const base = 4 + i * 8;
    pointers[i] = {
      pointerId: payload[base]! | (payload[base + 1]! << 8),
      xNorm: payload[base + 2]! | (payload[base + 3]! << 8),
      yNorm: payload[base + 4]! | (payload[base + 5]! << 8)
    };
  }
  return { action, actionIndex, pointers };
}

/** Decode a 16-byte aligned Audio PCM packet (`[0]=0x02`). */
export function decodeAudioPacket(payload: Uint8Array): AudioPacket {
  if (payload.byteLength < 16) {
    throw new Error(`Audio payload too short: ${payload.byteLength}`);
  }
  if (payload[0] !== AUDIO_MAGIC) {
    throw new Error(`Invalid audio magic: 0x${payload[0]!.toString(16)}`);
  }
  const streamId = payload[1]!;
  const codec = payload[2]!;
  const flags = payload[3]!;
  const sampleRate =
    (payload[4]! | (payload[5]! << 8) | (payload[6]! << 16) | (payload[7]! << 24)) >>> 0;
  const tsLo =
    (payload[8]! | (payload[9]! << 8) | (payload[10]! << 16) | (payload[11]! << 24)) >>> 0;
  const tsHi =
    (payload[12]! | (payload[13]! << 8) | (payload[14]! << 16) | (payload[15]! << 24)) >>> 0;
  const timestampUs = (BigInt(tsHi) << 32n) | BigInt(tsLo);

  const pcmByteLen = (payload.byteLength - 16) & ~1;
  const pcmBuf = new ArrayBuffer(pcmByteLen);
  new Uint8Array(pcmBuf).set(payload.subarray(16, 16 + pcmByteLen));
  const pcm = new Int16Array(pcmBuf);

  return {
    streamId,
    codec,
    flags,
    duck: (flags & AUDIO_FLAG_DUCK) !== 0,
    end: (flags & AUDIO_FLAG_END) !== 0,
    stereo: (flags & AUDIO_FLAG_STEREO) !== 0,
    sampleRate,
    timestampUs,
    pcm
  };
}

/** Encode a 16-byte aligned Audio PCM packet (for unit tests & synthetic generators). */
export function encodeAudioPacket(params: {
  streamId: number;
  codec?: number;
  flags: number;
  sampleRate: number;
  timestampUs: bigint;
  pcm: Int16Array;
}): Uint8Array {
  const pcmBytes = new Uint8Array(params.pcm.buffer, params.pcm.byteOffset, params.pcm.byteLength);
  const out = new Uint8Array(16 + pcmBytes.byteLength);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);
  out[0] = AUDIO_MAGIC;
  out[1] = params.streamId & 0xff;
  out[2] = (params.codec ?? AUDIO_CODEC_PCM_S16LE) & 0xff;
  out[3] = params.flags & 0xff;
  view.setUint32(4, params.sampleRate >>> 0, true);
  view.setBigUint64(8, params.timestampUs, true);
  out.set(pcmBytes, 16);
  return out;
}

class DecodedVideoPacket implements VideoPacket {
  readonly flags: number;
  readonly isKeyframe: boolean;
  readonly isSpsPpsOnly: boolean;
  readonly seq: number;
  readonly timestampUsNumber: number;
  readonly timestampMs: number;
  readonly width: number;
  readonly height: number;
  readonly data: Uint8Array;
  private readonly tsLo: number;
  private readonly tsHi: number;

  constructor(
    flags: number,
    seq: number,
    tsLo: number,
    tsHi: number,
    width: number,
    height: number,
    data: Uint8Array
  ) {
    this.flags = flags;
    this.isKeyframe = (flags & VIDEO_FLAG_KEYFRAME) !== 0;
    this.isSpsPpsOnly = (flags & VIDEO_FLAG_SPS_PPS_ONLY) !== 0;
    this.seq = seq;
    this.tsLo = tsLo;
    this.tsHi = tsHi;
    const timestampUsNumber = tsLo + tsHi * TWO_POW_32;
    this.timestampUsNumber = timestampUsNumber;
    this.timestampMs = timestampUsNumber / 1000;
    this.width = width;
    this.height = height;
    this.data = data;
  }

  get timestampUs(): bigint {
    return (BigInt(this.tsHi) << 32n) | BigInt(this.tsLo);
  }
}

/** Decode a 16-byte aligned Video frame payload (`[0]=0x01`) from the Video Uni Stream. */
export function decodeVideoPacket(payload: Uint8Array): VideoPacket {
  if (payload.byteLength < 16) {
    throw new Error(`Video payload too short: ${payload.byteLength}`);
  }
  if (payload[0] !== VIDEO_MAGIC) {
    throw new Error(`Invalid video magic: 0x${payload[0]!.toString(16)}`);
  }
  const flags = payload[1]!;
  const seq = payload[2]! | (payload[3]! << 8);
  const tsLo =
    (payload[4]! | (payload[5]! << 8) | (payload[6]! << 16) | (payload[7]! << 24)) >>> 0;
  const tsHi =
    (payload[8]! | (payload[9]! << 8) | (payload[10]! << 16) | (payload[11]! << 24)) >>> 0;
  const width = payload[12]! | (payload[13]! << 8);
  const height = payload[14]! | (payload[15]! << 8);
  const data = payload.subarray(16);

  return new DecodedVideoPacket(flags, seq, tsLo, tsHi, width, height, data);
}

/** Encode a `[len: u32 LE][16B header + annexB]` Video Uni Stream frame (for unit tests). */
export function encodeVideoStreamFrame(params: {
  flags: number;
  seq: number;
  timestampUs: bigint;
  width: number;
  height: number;
  data: Uint8Array;
}): Uint8Array {
  const frameLen = 16 + params.data.byteLength;
  const out = new Uint8Array(4 + frameLen);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);
  view.setUint32(0, frameLen, true);
  out[4] = VIDEO_MAGIC;
  out[5] = params.flags & 0xff;
  view.setUint16(6, params.seq & 0xffff, true);
  view.setBigUint64(8, params.timestampUs, true);
  view.setUint16(16, params.width & 0xffff, true);
  view.setUint16(18, params.height & 0xffff, true);
  out.set(params.data, 20);
  return out;
}

class ByteAccumulator {
  private buf: Uint8Array;
  private readPos = 0;
  private writePos = 0;

  constructor(initialCapacity = 65_536) {
    this.buf = new Uint8Array(initialCapacity);
  }

  get available(): number {
    return this.writePos - this.readPos;
  }

  append(chunk: Uint8Array): void {
    if (chunk.byteLength === 0) return;
    const avail = this.available;
    if (this.buf.byteLength - this.writePos < chunk.byteLength) {
      if (this.buf.byteLength - avail >= chunk.byteLength && this.readPos > 0) {
        this.buf.copyWithin(0, this.readPos, this.writePos);
        this.writePos = avail;
        this.readPos = 0;
      } else {
        let nextCap = this.buf.byteLength;
        const needed = avail + chunk.byteLength;
        while (nextCap < needed) {
          nextCap *= 2;
        }
        const grown = new Uint8Array(nextCap);
        grown.set(this.buf.subarray(this.readPos, this.writePos), 0);
        this.buf = grown;
        this.writePos = avail;
        this.readPos = 0;
      }
    }
    this.buf.set(chunk, this.writePos);
    this.writePos += chunk.byteLength;
  }

  peekByte(offset = 0): number {
    return this.buf[this.readPos + offset]!;
  }

  peekUint32LE(offset = 0): number {
    const b = this.buf;
    const p = this.readPos + offset;
    return (b[p]! | (b[p + 1]! << 8) | (b[p + 2]! << 16) | (b[p + 3]! << 24)) >>> 0;
  }

  consumeCopy(skipHeader: number, length: number): Uint8Array {
    const start = this.readPos + skipHeader;
    const end = start + length;
    const out = this.buf.slice(start, end);
    this.readPos = end;
    if (this.readPos === this.writePos) {
      this.readPos = 0;
      this.writePos = 0;
    }
    return out;
  }
}

/**
 * Incremental parser for Control Bidi Stream frames:
 * `[msgType: u8][len: u32 LE][payload: len bytes]`.
 */
export class ControlStreamParser {
  private readonly acc = new ByteAccumulator(65_536);

  push(chunk: Uint8Array, onFrame: (frame: ControlFrame) => void): void {
    this.acc.append(chunk);
    while (this.acc.available >= 5) {
      const msgType = this.acc.peekByte(0);
      const len = this.acc.peekUint32LE(1);
      if (len > MAX_CONTROL_PAYLOAD_BYTES) {
        throw new Error(`Control frame length ${len} exceeds max ${MAX_CONTROL_PAYLOAD_BYTES}`);
      }
      if (this.acc.available < 5 + len) {
        break;
      }
      const payload = this.acc.consumeCopy(5, len);
      onFrame({ msgType, payload });
    }
  }
}

/**
 * Incremental parser for Video Uni Stream length-prefixed frames:
 * `[len: u32 LE][payload: len bytes]`.
 *
 * Emits zero-copy views into the incoming chunk or internal accumulator; consumers must consume
 * synchronously (e.g., `new EncodedVideoChunk(...)` copies synchronously per WebCodecs spec) or `.slice()`.
 */
export class VideoStreamParser {
  private buf = new Uint8Array(131_072);
  private readPos = 0;
  private writePos = 0;

  push(chunk: Uint8Array, onPayload: (payload: Uint8Array) => void): void {
    const chunkLen = chunk.byteLength;
    if (chunkLen === 0) return;

    // Zero-copy fast path when no partial frame is buffered.
    if (this.readPos === this.writePos) {
      let pos = 0;
      while (chunkLen - pos >= 4) {
        const len =
          (chunk[pos]! | (chunk[pos + 1]! << 8) | (chunk[pos + 2]! << 16) | (chunk[pos + 3]! << 24)) >>> 0;
        if (len > MAX_VIDEO_FRAME_BYTES) {
          throw new Error(`Video frame length ${len} exceeds max ${MAX_VIDEO_FRAME_BYTES}`);
        }
        if (chunkLen - pos < 4 + len) {
          break;
        }
        const start = pos + 4;
        pos = start + len;
        onPayload(chunk.subarray(start, pos));
      }
      if (pos === chunkLen) return;
      const rem = pos > 0 ? chunk.subarray(pos) : chunk;
      const remLen = rem.byteLength;
      if (this.buf.byteLength < remLen) {
        let nextCap = this.buf.byteLength;
        while (nextCap < remLen) nextCap *= 2;
        this.buf = new Uint8Array(nextCap);
      }
      this.buf.set(rem, 0);
      this.readPos = 0;
      this.writePos = remLen;
      return;
    }

    const avail = this.writePos - this.readPos;
    if (this.buf.byteLength - this.writePos < chunkLen) {
      if (this.buf.byteLength - avail >= chunkLen && this.readPos > 0) {
        this.buf.copyWithin(0, this.readPos, this.writePos);
        this.writePos = avail;
        this.readPos = 0;
      } else {
        let nextCap = this.buf.byteLength;
        const needed = avail + chunkLen;
        while (nextCap < needed) nextCap *= 2;
        const grown = new Uint8Array(nextCap);
        grown.set(this.buf.subarray(this.readPos, this.writePos), 0);
        this.buf = grown;
        this.writePos = avail;
        this.readPos = 0;
      }
    }
    const buf = this.buf;
    buf.set(chunk, this.writePos);
    let writePos = this.writePos + chunkLen;
    let readPos = this.readPos;

    while (writePos - readPos >= 4) {
      const len =
        (buf[readPos]! | (buf[readPos + 1]! << 8) | (buf[readPos + 2]! << 16) | (buf[readPos + 3]! << 24)) >>> 0;
      if (len > MAX_VIDEO_FRAME_BYTES) {
        this.readPos = readPos;
        this.writePos = writePos;
        throw new Error(`Video frame length ${len} exceeds max ${MAX_VIDEO_FRAME_BYTES}`);
      }
      if (writePos - readPos < 4 + len) {
        break;
      }
      const start = readPos + 4;
      readPos = start + len;
      if (readPos === writePos) {
        this.readPos = 0;
        this.writePos = 0;
      } else {
        this.readPos = readPos;
        this.writePos = writePos;
      }
      onPayload(buf.subarray(start, readPos));
      if (this.writePos === 0) return;
      readPos = this.readPos;
      writePos = this.writePos;
    }

    this.readPos = readPos;
    this.writePos = writePos;
  }
}
