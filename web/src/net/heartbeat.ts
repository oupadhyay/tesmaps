/**
 * Tiny 1-byte `[0x00]` datagrams from the page to the phone during alternating minutes, keeping the car's Wi-Fi
 * awake between frames and giving the phone faster packet-loss feedback. Shares a single transport-owned datagram
 * writer so `"heartbeat"` and `"datagram_touch"` can run concurrently without WritableStream lock conflicts.
 */

/** Below the 100 ms after which Wi-Fi drivers usually start to sleep. 0 turns the heartbeat off. */
export const HEARTBEAT_MS: number = 50;
/**
 * Only the car can show whether this helps. So the heartbeat is on in every other minute of the clock, and the
 * telemetry says when: compare the stalls of both kinds of minutes. 0 keeps it on all the time.
 */
export const HEARTBEAT_ALTERNATE_MS: number = 60_000;

const BEAT = new Uint8Array([0]);

export function isHeartbeatOn(
  wallMs: number,
  everyMs = HEARTBEAT_MS,
  alternateMs = HEARTBEAT_ALTERNATE_MS
): boolean {
  return everyMs > 0 && (alternateMs === 0 || Math.floor(wallMs / alternateMs) % 2 === 0);
}

export class Heartbeat {
  private readonly timer: ReturnType<typeof globalThis.setInterval>;

  private constructor(
    getWriter: () => WritableStreamDefaultWriter<Uint8Array> | null,
    onWriteError?: (writer: WritableStreamDefaultWriter<Uint8Array>) => void
  ) {
    const startTimer = typeof window !== "undefined" ? window.setInterval : globalThis.setInterval;
    this.timer = startTimer(() => {
      if (!isHeartbeatOn(Date.now())) return;
      const writer = getWriter();
      if (!writer) return;
      if (writer.desiredSize === null) {
        onWriteError?.(writer);
        return;
      }
      if ((writer.desiredSize ?? 0) > 0) {
        void writer.write(BEAT).catch(() => {
          onWriteError?.(writer);
        });
      }
    }, HEARTBEAT_MS) as ReturnType<typeof globalThis.setInterval>;
  }

  /**
   * Starts sending keep-alive datagrams through the caller-owned writer returned by [getWriter].
   * Returns null if disabled or if no datagram writer is currently available.
   */
  static start(
    getWriter: () => WritableStreamDefaultWriter<Uint8Array> | null,
    onWriteError?: (writer: WritableStreamDefaultWriter<Uint8Array>) => void
  ): Heartbeat | null {
    if (HEARTBEAT_MS === 0 || !getWriter()) return null;
    return new Heartbeat(getWriter, onWriteError);
  }

  stop(): void {
    const stopTimer = typeof window !== "undefined" ? window.clearInterval : globalThis.clearInterval;
    stopTimer(this.timer as unknown as number);
  }
}
