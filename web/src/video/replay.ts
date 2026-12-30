import type { VideoPacket } from "../protocol/wire.ts";

/** Test support: plays a recorded or generated frame schedule through a video pipeline on a virtual clock. */

export interface ReplayFrame {
  /** When the phone made the frame, and when it reached the page. */
  readonly ts: number;
  readonly at: number;
}

export interface ReplayResult {
  received: number;
  drawn: number;
  notDrawnPercent: number;
  /** Gaps over 100 ms between two drawn pictures. */
  pauses: number;
  /** Largest step between two drawn pictures, in the phone's time. */
  largestJumpMs: number;
  /** Time from the phone to the screen. */
  delayP50: number;
  delayP95: number;
  keyframeRequests: number;
  lastDrawnTs: number;
}

interface Pipeline {
  enqueuePacket(pkt: VideoPacket): void;
}

const REFRESH_MS = 1000 / 60;
const DECODE_MS = 3;
/** Android Auto sends a keyframe this long after a request, because its video has to restart. */
const KEYFRAME_MS = 600;

function random(seed: number): () => number {
  let state = seed;
  return () => {
    state = (state * 1664525 + 1013904223) % 4294967296;
    return state / 4294967296;
  };
}

/**
 * A schedule like the first car test: 38 to 60 fps from the phone, a few ms of jitter, and frequent Wi-Fi
 * pauses of 30 to 160 ms, rarely 340 ms, after which all delayed frames arrive together.
 */
export function carLikeSchedule(seconds: number, seed: number, pauseEveryMs = 500): ReplayFrame[] {
  const rand = random(seed);
  const frames: ReplayFrame[] = [];
  let pauseAt = pauseEveryMs * rand();
  let pauseEnd = 0;
  let last = 0;
  for (let slot = 0; slot * REFRESH_MS < seconds * 1000; slot++) {
    const ts = slot * REFRESH_MS;
    // The phone skips more frames in some seconds than in others.
    if (rand() < (Math.floor(ts / 3000) % 2 ? 0.35 : 0.05)) continue;
    let at = ts + 6 - 8 * Math.log(1 - rand() * 0.98);
    if (at >= pauseAt) {
      pauseEnd = at + (rand() < 0.01 ? 340 : 30 + 130 * rand());
      pauseAt = pauseEnd + pauseEveryMs * 2 * rand();
    }
    at = Math.max(at, pauseEnd, last);
    last = at;
    frames.push({ ts, at });
  }
  return frames;
}

/** [stub] replaces a global, as `vi.stubGlobal` does. */
export function replay(
  schedule: readonly ReplayFrame[],
  create: (canvas: HTMLCanvasElement, onRequestIdr: () => void) => Pipeline,
  stub: (name: string, value: unknown) => void
): ReplayResult {
  let now = 0;
  let id = 0;
  const events: { at: number; id: number; run: () => void }[] = [];
  const runAt = (at: number, run: () => void) => {
    events.push({ at, id: id++, run });
  };

  const drawn: { ts: number; at: number }[] = [];
  let keyframeAt = 0;
  let keyframeRequests = 0;

  stub("performance", { now: () => now });
  stub("window", {
    devicePixelRatio: 1,
    innerWidth: 1920,
    innerHeight: 1080,
    requestAnimationFrame: (run: (refreshAt: number) => void) => {
      runAt((Math.floor(now / REFRESH_MS + 1e-6) + 1) * REFRESH_MS, () => run(now));
      return 1;
    },
    cancelAnimationFrame: () => {}
  });
  stub("EncodedVideoChunk", class {
    timestamp: number;
    constructor(init: { timestamp: number }) {
      this.timestamp = init.timestamp;
    }
  });
  stub("VideoDecoder", class {
    state = "unconfigured";
    decodeQueueSize = 0;
    private busyUntil = 0;
    constructor(private readonly init: { output: (frame: unknown) => void }) {}
    configure(): void {
      this.state = "configured";
    }
    decode(chunk: { timestamp: number }): void {
      this.decodeQueueSize++;
      this.busyUntil = Math.max(now, this.busyUntil) + DECODE_MS;
      runAt(this.busyUntil, () => {
        this.decodeQueueSize--;
        if (this.state === "configured") {
          this.init.output({ timestamp: chunk.timestamp, displayWidth: 1920, displayHeight: 1080, close: () => {} });
        }
      });
    }
    close(): void {
      this.state = "closed";
    }
  });

  const canvas = {
    width: 0,
    height: 0,
    clientWidth: 1920,
    clientHeight: 1080,
    addEventListener: () => {},
    getContext: (kind: string) =>
      kind === "2d"
        ? { fillRect: () => {}, drawImage: (frame: { timestamp: number }) => drawn.push({ ts: frame.timestamp / 1000, at: now }) }
        : null
  } as unknown as HTMLCanvasElement;

  const video = create(canvas, () => {
    keyframeRequests++;
    if (keyframeAt <= now) keyframeAt = now + KEYFRAME_MS;
  });
  schedule.forEach((frame, index) => {
    runAt(frame.at, () => {
      const isKeyframe = index === 0 || (keyframeAt > 0 && now >= keyframeAt);
      if (isKeyframe) keyframeAt = 0;
      video.enqueuePacket({
        isKeyframe,
        isSpsPpsOnly: false,
        width: 1920,
        height: 1080,
        timestampUs: Math.round(frame.ts * 1000),
        data: new Uint8Array([0, 0, 0, 1, isKeyframe ? 0x65 : 0x41])
      } as unknown as VideoPacket);
    });
  });

  const endsAt = schedule.at(-1)!.at + 3000;
  while (events.length > 0) {
    let first = 0;
    for (let i = 1; i < events.length; i++) {
      const a = events[i]!;
      const b = events[first]!;
      if (a.at < b.at || (a.at === b.at && a.id < b.id)) first = i;
    }
    const event = events.splice(first, 1)[0]!;
    // A pipeline that is stuck asks for display refreshes forever.
    if (event.at > endsAt) break;
    now = event.at;
    event.run();
  }

  const delays = drawn.map((d) => d.at - d.ts).sort((a, b) => a - b);
  const steps = drawn.slice(1).map((d, i) => ({ media: d.ts - drawn[i]!.ts, wall: d.at - drawn[i]!.at }));
  return {
    received: schedule.length,
    drawn: drawn.length,
    notDrawnPercent: (100 * (schedule.length - drawn.length)) / schedule.length,
    pauses: steps.filter((s) => s.wall > 100).length,
    largestJumpMs: Math.max(...steps.map((s) => s.media)),
    delayP50: delays[Math.floor(delays.length * 0.5)]!,
    delayP95: delays[Math.floor(delays.length * 0.95)]!,
    keyframeRequests,
    lastDrawnTs: drawn.at(-1)?.ts ?? 0
  };
}
