export const CTRL_TYPE_JSON = 0x01;
export const CTRL_TYPE_AUDIO = 0x02;
export const CTRL_TYPE_TOUCH = 0x10;

export const VIDEO_MAGIC = 0x01;
export const VIDEO_FLAG_KEYFRAME = 0x01;
export const VIDEO_FLAG_SPS_PPS_ONLY = 0x02;
/** Android Auto had to wait for the link before this frame, so the gap before it is no still picture. */
export const VIDEO_FLAG_AFTER_HOLD = 0x04;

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
export type VideoPreset = "1080p60" | "720p60";
export type ThemeMode = "dark" | "light";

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
  readonly isAfterHold: boolean;
  readonly seq: number;
  /** A number holds microseconds exactly for 285 years, and costs less than a bigint for each frame. */
  readonly timestampUs: number;
  readonly width: number;
  readonly height: number;
  /** Valid only until the callback that got this packet returns. */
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
  /** Valid only until the callback that got this frame returns. */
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

export function videoPresetDimensions(preset: VideoPreset): {
  width: number;
  height: number;
  fps: number;
} {
  return preset === "720p60"
    ? { width: 1280, height: 720, fps: 60 }
    : { width: 1920, height: 1080, fps: 60 };
}

/** Encode a Control Bidi Stream frame: `[msgType: u8][len: u32 LE][payload]`. */
export function encodeControlFrame(msgType: number, payload: Uint8Array): Uint8Array {
  const out = new Uint8Array(5 + payload.byteLength);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);
  out[0] = msgType & 0xff;
  view.setUint32(1, payload.byteLength, true);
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
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);
  out[0] = TOUCH_MAGIC;
  out[1] = action & 0xff;
  out[2] = Math.min(actionIndex, count - 1) & 0xff;
  out[3] = count & 0xff;
  for (let i = 0; i < count; i++) {
    const p = pointers[i]!;
    const base = 4 + i * 8;
    view.setUint16(base, clampU16(p.pointerId), true);
    view.setUint16(base + 2, clampU16(p.xNorm), true);
    view.setUint16(base + 4, clampU16(p.yNorm), true);
    view.setUint16(base + 6, 0, true);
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
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const pointers: TouchPointer[] = [];
  for (let i = 0; i < pointerCount; i++) {
    const base = 4 + i * 8;
    pointers.push({
      pointerId: view.getUint16(base, true),
      xNorm: view.getUint16(base + 2, true),
      yNorm: view.getUint16(base + 4, true)
    });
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
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const streamId = payload[1]!;
  const codec = payload[2]!;
  const flags = payload[3]!;
  const sampleRate = view.getUint32(4, true);
  const timestampUs = view.getBigUint64(8, true);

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

/** Decode a 16-byte aligned Video frame payload (`[0]=0x01`) from the Video Uni Stream. */
export function decodeVideoPacket(payload: Uint8Array): VideoPacket {
  if (payload.byteLength < 16) {
    throw new Error(`Video payload too short: ${payload.byteLength}`);
  }
  if (payload[0] !== VIDEO_MAGIC) {
    throw new Error(`Invalid video magic: 0x${payload[0]!.toString(16)}`);
  }
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const flags = payload[1]!;
  const seq = view.getUint16(2, true);
  const timestampUs = view.getUint32(8, true) * 2 ** 32 + view.getUint32(4, true);
  const width = view.getUint16(12, true);
  const height = view.getUint16(14, true);
  const data = payload.subarray(16);

  return {
    flags,
    isKeyframe: (flags & VIDEO_FLAG_KEYFRAME) !== 0,
    isSpsPpsOnly: (flags & VIDEO_FLAG_SPS_PPS_ONLY) !== 0,
    isAfterHold: (flags & VIDEO_FLAG_AFTER_HOLD) !== 0,
    seq,
    timestampUs,
    width,
    height,
    data
  };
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

/**
 * Cuts a stream into messages of `[header][payload]`. A message that arrives in one chunk is passed on without a copy.
 * Only the parts of a message that is split over several chunks are copied together, once.
 */
class MessageSplitter {
  private partial = new Uint8Array(65_536);
  private partialLength = 0;

  constructor(
    private readonly headerLength: number,
    /** Length of the payload, from the header. Throws if it cannot be right. */
    private readonly payloadLength: (header: DataView) => number
  ) {}

  /** [onMessage] gets the whole message, which is valid only until it returns. */
  push(chunk: Uint8Array, onMessage: (message: Uint8Array) => void): void {
    let at = 0;
    while (this.partialLength > 0 && at < chunk.byteLength) {
      const needed = this.messageLength(this.partial, this.partialLength) ?? this.headerLength;
      const taken = Math.min(needed - this.partialLength, chunk.byteLength - at);
      this.keep(chunk.subarray(at, at + taken), needed);
      at += taken;
      if (this.messageLength(this.partial, this.partialLength) === this.partialLength) {
        const message = this.partial.subarray(0, this.partialLength);
        this.partialLength = 0;
        onMessage(message);
      }
    }
    while (at < chunk.byteLength) {
      const rest = chunk.subarray(at);
      const length = this.messageLength(rest, rest.byteLength);
      if (length === null || length > rest.byteLength) return this.keep(rest, length ?? this.headerLength);
      onMessage(rest.subarray(0, length));
      at += length;
    }
  }

  /** Null while the header is not complete. */
  private messageLength(bytes: Uint8Array, available: number): number | null {
    if (available < this.headerLength) return null;
    return this.headerLength + this.payloadLength(new DataView(bytes.buffer, bytes.byteOffset, this.headerLength));
  }

  private keep(bytes: Uint8Array, room: number): void {
    if (this.partial.byteLength < room) {
      const larger = new Uint8Array(Math.max(room, this.partial.byteLength * 2));
      larger.set(this.partial.subarray(0, this.partialLength));
      this.partial = larger;
    }
    this.partial.set(bytes, this.partialLength);
    this.partialLength += bytes.byteLength;
  }
}

/**
 * Incremental parser for Control Bidi Stream frames:
 * `[msgType: u8][len: u32 LE][payload: len bytes]`.
 */
export class ControlStreamParser {
  private readonly splitter = new MessageSplitter(5, (header) => {
    const length = header.getUint32(1, true);
    if (length > MAX_CONTROL_PAYLOAD_BYTES) {
      throw new Error(`Control frame length ${length} exceeds max ${MAX_CONTROL_PAYLOAD_BYTES}`);
    }
    return length;
  });

  push(chunk: Uint8Array, onFrame: (frame: ControlFrame) => void): void {
    this.splitter.push(chunk, (message) => onFrame({ msgType: message[0]!, payload: message.subarray(5) }));
  }
}

/**
 * Incremental parser for Video Uni Stream length-prefixed frames:
 * `[len: u32 LE][payload: len bytes]`.
 */
export class VideoStreamParser {
  private readonly splitter = new MessageSplitter(4, (header) => {
    const length = header.getUint32(0, true);
    if (length > MAX_VIDEO_FRAME_BYTES) {
      throw new Error(`Video frame length ${length} exceeds max ${MAX_VIDEO_FRAME_BYTES}`);
    }
    return length;
  });

  push(chunk: Uint8Array, onPayload: (payload: Uint8Array) => void): void {
    this.splitter.push(chunk, (message) => onPayload(message.subarray(4)));
  }
}
