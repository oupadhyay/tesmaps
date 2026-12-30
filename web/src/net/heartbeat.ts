/**
 * Tiny datagrams from the page to the phone, for two reasons. They can keep the car's Wi-Fi from sleeping between
 * frames, and each one carries what the page has received so far, so the phone sees sooner that packets were lost.
 * The phone does not read them. An older phone app ignores them.
 */

/** Below the 100 ms after which Wi-Fi drivers usually start to sleep. 0 turns the heartbeat off. */
export const HEARTBEAT_MS: number = 50;
/**
 * Only the car can show whether this helps. So the heartbeat is on in every other minute of the clock, and the
 * telemetry says when: compare the stalls of both kinds of minutes. 0 keeps it on all the time.
 */
export const HEARTBEAT_ALTERNATE_MS: number = 60_000;

const BEAT = new Uint8Array([0]);

export function isHeartbeatOn(wallMs: number, everyMs = HEARTBEAT_MS, alternateMs = HEARTBEAT_ALTERNATE_MS): boolean {
  return everyMs > 0 && (alternateMs === 0 || Math.floor(wallMs / alternateMs) % 2 === 0);
}

export class Heartbeat {
  private readonly writer: WritableStreamDefaultWriter<Uint8Array>;
  private readonly timer: ReturnType<typeof setInterval>;

  private constructor(datagrams: WebTransportDatagrams) {
    // One that waited for the radio proves nothing any more.
    datagrams.outgoingMaxAge = HEARTBEAT_MS;
    this.writer = (datagrams.createWritable?.() ?? datagrams.writable!).getWriter();
    this.writer.closed.catch(() => {});
    this.timer = setInterval(() => {
      if (isHeartbeatOn(Date.now()) && (this.writer.desiredSize ?? 0) > 0) this.writer.write(BEAT).catch(() => {});
    }, HEARTBEAT_MS);
  }

  /** Null if it is turned off or the browser has no datagrams. */
  static start(datagrams: WebTransportDatagrams | undefined): Heartbeat | null {
    if (HEARTBEAT_MS === 0 || !(datagrams?.writable || datagrams?.createWritable)) return null;
    try {
      return new Heartbeat(datagrams);
    } catch {
      return null;
    }
  }

  stop(): void {
    clearInterval(this.timer);
  }
}
