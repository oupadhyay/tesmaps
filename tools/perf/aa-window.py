#!/usr/bin/env python3
"""
What does Android Auto do while the car does not acknowledge its video? A bare head unit that decides about each ACK.

  aa-window.py hold  [--seconds 1 5 15]    no ACK for so long: does it skip, queue, resume, restart or hang up?
  aa-window.py late  [--ms 0 50 100 300]   every ACK late by so much
  aa-window.py pace  [--fps 60 30 45 30]   ACKs at this rate: is the picture steady, and what does it cost (--power)?
  aa-window.py steady [--seconds 60]       normal ACKs, for comparison with --version 6.1 or another --window

  --version 1.6   protocol that we ask for; from 6.0 it is said to send a keyframe every 2 s and to need no ACKs
  --window 10     frames that may wait for an ACK      --still   do not move the map
  --power         also record the power rails in each step
  --port 5277     with --identity <folder>; the fake Android Auto on this Mac needs its own port and identity

It drags the map around by itself, so that there is always something to draw. Before you start, on the phone:
Android Auto settings > three dots > Start head unit server. The app 'tesmaps' must be stopped (it would take the one
connection that this server has). The script connects once, never probes, and always says goodbye.
"""
import argparse
import collections
import json
import math
import socket
import struct
import sys
import threading
import time
from pathlib import Path

import aap
import phone

WIDTH, HEIGHT = 1920, 1080


def discovery(density):
    """The same head unit as AapMessages.kt describes. Driving status stays 'unrestricted'."""
    p = aap.proto
    pcm = p((1, 16000), (2, 16), (3, 1))
    return p(
        (1, p((1, aap.SENSOR), (2, p((1, p((1, 13))), (1, p((1, 10))))))),
        (1, p((1, aap.VIDEO), (3, p((1, 3), (4, p((1, 3), (2, 1), (3, 0), (4, 0), (5, density), (10, 3))), (5, 1))))),
        (1, p((1, aap.INPUT), (4, p((2, p((1, WIDTH), (2, HEIGHT), (3, 1))))))),
        (1, p((1, aap.SYSTEM_AUDIO), (3, p((1, 1), (2, 2), (3, pcm))))),
        (1, p((1, aap.MICROPHONE), (5, p((1, 1), (2, pcm))))),
        (6, 0), (14, "tesmaps"), (15, 0),
        (16, p((1, p((1, 3000), (2, 1000), (3, 200), (4, 5))))),
        (17, p(*[(n, v) for n, v in enumerate(["tesmaps", "tesmaps", "2026", "tesmaps", "tesmaps", "tesmaps", "1", "0.1.0"], 1)])),
    )


class HeadUnit:
    def __init__(self, args):
        self.args = args
        self.frames = []  # (arrival s, Android Auto's timestamp s, bytes, is keyframe)
        self.acks = collections.deque()  # when each owed ACK is due, or None while they are held
        self.mode = ("now", 0)
        self.last_ack = 0.0
        self.session = 0
        self.ended = None
        self.on_screen = threading.Event()
        self.goodbye = threading.Event()
        self.changed = threading.Condition()
        sock = socket.create_connection(("127.0.0.1", args.port), timeout=5)
        sock.settimeout(15)
        identity = Path(args.identity).expanduser()
        self.link = aap.Link(sock, aap.context(False, identity / "headunit.crt", identity / "headunit.key"), False)
        try:
            self.link.send_plain(aap.VERSION_REQUEST, struct.pack(">HH", *map(int, args.version.split("."))))
            try:
                _, _, body = self.link.receive()
            except (EOFError, OSError) as error:
                raise SystemExit(f"No answer ({error}). Stop and start the head unit server on the phone, then run this again.")
            major, minor, status = struct.unpack(">HHh", body[:6])
            print(f"asked for {args.version}, Android Auto answered {major}.{minor}, status {status}")
            if status:
                raise SystemExit("It refused this version.")
            self.link.handshake()
            self.link.send_plain(aap.AUTH_COMPLETE, aap.proto((1, 0)))
        except BaseException:
            self.link.close()
            raise
        for job in (self.read, self.acknowledge):
            threading.Thread(target=job, daemon=True).start()

    def read(self):
        link = self.link
        try:
            while self.ended is None:
                channel, id, body = link.receive()
                now = time.monotonic()
                if id == aap.OPEN_REQUEST and channel:
                    link.send(channel, aap.OPEN_RESPONSE, aap.proto((1, 0)), control=True)
                elif channel == aap.CONTROL:
                    self.on_control(id, body)
                elif channel in (aap.VIDEO, aap.SYSTEM_AUDIO):
                    self.on_media(channel, id, body, now)
                elif channel == aap.SENSOR and id == aap.SENSOR_REQUEST:
                    link.send(channel, aap.SENSOR_RESPONSE, aap.proto((1, 0)))
                    kind = aap.parse(body).get(1, [0])[0]
                    if kind in (10, 13):
                        report = (10, aap.proto((1, 1))) if kind == 10 else (13, aap.proto((1, 0)))
                        link.send(channel, aap.SENSOR_BATCH, aap.proto(report))
                elif channel == aap.INPUT and id == aap.KEY_BINDING_REQUEST:
                    link.send(channel, aap.KEY_BINDING_RESPONSE, aap.proto((1, 0)))
                elif channel == aap.MICROPHONE and id == aap.MEDIA_SETUP:
                    link.send(channel, aap.MEDIA_CONFIG, aap.proto((1, 2), (2, 1), (3, 0)))
                elif channel == aap.MICROPHONE and id == aap.MICROPHONE_REQUEST:
                    link.send(channel, aap.MICROPHONE_RESPONSE, aap.proto((1, -7), (2, 0)))
        except (EOFError, OSError) as error:
            self.ended = self.ended or f"{error or type(error).__name__}"

    def on_control(self, id, body):
        send = self.link.send
        if id == aap.DISCOVERY_REQUEST:
            send(0, aap.DISCOVERY_RESPONSE, discovery(200))
        elif id == aap.PING_REQUEST:
            send(0, aap.PING_RESPONSE, aap.proto((1, aap.parse(body).get(1, [0])[0])))
        elif id == aap.NAV_FOCUS_REQUEST:
            send(0, aap.NAV_FOCUS, aap.proto((1, 2)))
        elif id == aap.AUDIO_FOCUS_REQUEST:
            send(0, aap.AUDIO_FOCUS, aap.proto((1, {2: 2, 3: 7, 4: 3}.get(aap.parse(body).get(1, [1])[0], 1))))
        elif id == aap.BYE_REQUEST:
            self.ended = f"Android Auto said goodbye, reason {aap.parse(body).get(1, ['?'])[0]}"
            send(0, aap.BYE_RESPONSE)
        elif id == aap.BYE_RESPONSE:
            self.ended = "goodbye"
            self.goodbye.set()

    def on_media(self, channel, id, body, now):
        video = channel == aap.VIDEO
        if id == aap.MEDIA_SETUP:
            self.link.send(channel, aap.MEDIA_CONFIG, aap.proto((1, 2), (2, self.args.window if video else 16), (3, 0)))
            if video:
                self.link.send(channel, aap.VIDEO_FOCUS, aap.proto((1, 1), (2, 1)))
        elif id == aap.MEDIA_START:
            session = aap.parse(body).get(1, [0])[0]
            if video:
                self.session = session
                with self.changed:
                    self.acks.clear()
            else:
                self.audio_session = session
        elif id == aap.VIDEO_FOCUS_REQUEST:
            self.link.send(channel, aap.VIDEO_FOCUS, aap.proto((1, 1), (2, 0)))
        elif id in (aap.CODEC_CONFIG, aap.MEDIA_DATA) and not video:
            self.link.send(channel, aap.MEDIA_ACK, aap.proto((1, self.audio_session), (2, 1)))
        elif id == aap.CODEC_CONFIG:
            self.link.send(channel, aap.MEDIA_ACK, aap.proto((1, self.session), (2, 1)))
        elif id == aap.MEDIA_DATA:
            nal = body[8:].find(b"\0\0\1")
            key = b"\0\0\1\x65" in body[8:200] or b"\0\0\1\x25" in body[8:200] or b"\0\0\1\x67" in body[8:200]
            self.frames.append((now, struct.unpack(">Q", body[:8])[0] / 1e6, len(body) - 8, key and nal >= 0))
            self.on_screen.set()
            with self.changed:
                self.acks.append(now)
                self.changed.notify_all()

    def acknowledge(self):
        while self.ended is None:
            with self.changed:
                kind, value = self.mode
                due = None
                if self.acks and kind != "hold":
                    due = self.acks[0] + (value if kind == "late" else 0)
                    if kind == "pace":
                        due = max(due, self.last_ack + 1 / value)
                wait = 1.0 if due is None else due - time.monotonic()
                if wait > 0:
                    self.changed.wait(wait)
                    continue
                self.acks.popleft()
                # Counting from the due time keeps the rate exact although each wake-up is a little late.
                self.last_ack = max(due, time.monotonic() - 0.005)
            try:
                self.link.send(aap.VIDEO, aap.MEDIA_ACK, aap.proto((1, self.session), (2, 1)))
            except OSError:
                return

    def set_mode(self, kind, value=0):
        with self.changed:
            self.mode = (kind, value)
            self.changed.notify_all()

    def touch(self, action, x, y):
        point = aap.proto((1, int(x * (WIDTH - 1))), (2, int(y * (HEIGHT - 1))), (3, 0))
        event = aap.proto((1, point), (2, 0), (3, action))
        self.link.send(aap.INPUT, aap.INPUT_REPORT, aap.proto((1, time.monotonic_ns()), (3, event)))

    def drag(self):
        """Pulls the map to one side and back, the same way each time, without a flick at the end."""
        side = 1
        try:
            while self.ended is None:
                self.touch(0, 0.62 - 0.2 * side, 0.5)
                for step in range(1, 181):
                    time.sleep(1 / 60)
                    self.touch(2, 0.62 - 0.2 * side * math.cos(math.pi * step / 180), 0.5 + 0.1 * math.sin(math.pi * step / 90))
                time.sleep(0.15)
                self.touch(1, 0.62 + 0.2 * side, 0.5)
                time.sleep(0.05)
                side = -side
        except OSError:
            pass

    def stop(self):
        """Without this, the phone's server takes no other connection until it is restarted by hand."""
        self.set_mode("now")
        if self.ended is None:
            try:
                self.link.send(0, aap.BYE_REQUEST, aap.proto((1, 1)))
                print("said goodbye," if self.goodbye.wait(3) else "said goodbye, NO ANSWER,", self.ended or "still open")
            except OSError as error:
                print(f"could not say goodbye: {error}")
        self.link.close()


def percentile(values, share):
    values = sorted(values)
    return values[min(len(values) - 1, int(share * len(values)))] if values else float("nan")


def describe(unit, name, begin, end):
    """One row: what arrived in this window, and how old it was against the calm time at the start."""
    got = [f for f in unit.frames if begin <= f[0] < end]
    ages = [(at - ts - unit.offset) * 1000 for at, ts, _, _ in got]
    gaps = [(b[0] - a[0]) * 1000 for a, b in zip(got, got[1:])]
    jumps = [(b[1] - a[1]) * 1000 for a, b in zip(got, got[1:])]
    return [name, f"{len(got) / (end - begin):.1f}", f"{percentile(gaps, .5):.0f}", f"{percentile(gaps, .95):.0f}", f"{max(gaps, default=0):.0f}",
            f"{max(jumps, default=0):.0f}", f"{percentile(ages, .5):.0f}", f"{max(ages, default=0):.0f}", sum(f[3] for f in got),
            f"{sum(f[2] for f in got) * 8 / 1e6 / (end - begin):.1f}"]


def by_size(unit):
    """
    Android Auto writes a frame above 16 KB in several pieces. If it waits for TCP's acknowledgement before the last one,
    large frames come late and small ones do not. Over adb, that acknowledgement is adbd's on the phone, so this shows
    the stall. It cannot switch it off: only the app sets TCP_QUICKACK.
    """
    # Against the quickest frame of the same two seconds, because the clocks of phone and Mac drift apart.
    quickest = {}
    for at, ts, _, _ in unit.normal:
        quickest[int(at / 2)] = min(quickest.get(int(at / 2), 1e18), at - ts)
    rows = []
    for name, low, high in (("up to 15 KB", 0, 15_000), ("above 17 KB", 17_000, 10**9)):
        late = [(at - ts - quickest[int(at / 2)]) * 1000 for at, ts, size, _ in unit.normal if low <= size < high]
        rows.append([name, len(late), *(f"{percentile(late, p):.1f}" for p in (.5, .95, .99))])
    phone.table(rows, ["frames, normal ACKs", "count", "late p50", "late p95", "late p99"])


HEAD = ["step", "fps", "gap p50", "gap p95", "gap max", "jump in its clock", "age p50", "age max", "keyframes", "Mbit/s"]


def step(unit, name, seconds, power=False):
    begin = time.monotonic()
    if power:
        import power as rails
        result = rails.record(name.replace(" ", "-"), seconds)
        unit.power.append(result)
    while time.monotonic() < begin + seconds and unit.ended is None:
        time.sleep(0.05)
    row = describe(unit, name, begin, time.monotonic())
    print("  ".join(str(c) for c in row), flush=True)
    if unit.ended:
        raise SystemExit(f"The session ended in the step '{name}': {unit.ended}")
    return row


def run(unit, args):
    unit.power = []
    print("waiting for the first picture")
    if not unit.on_screen.wait(30):
        raise SystemExit(f"No picture in 30 s ({unit.ended or 'the session is open'})")
    if not args.still:
        threading.Thread(target=unit.drag, daemon=True).start()
    time.sleep(5)  # Android Auto starts slowly.
    calm = unit.frames[-120:]
    unit.offset = min((at - ts for at, ts, _, _ in calm), default=0)
    first = len(unit.frames)
    rows = [step(unit, "calm", 5)]
    unit.normal = unit.frames[first:]
    if args.plan == "hold":
        for seconds in args.seconds or [1, 5, 15]:
            unit.set_mode("hold")
            rows.append(step(unit, f"no ACK for {seconds:g} s", seconds))
            unit.set_mode("now")
            rows.append(step(unit, "  1 s after", 1))
            sent = float(rows[-2][1]) * seconds
            if sent > args.window * 1.5 + 2:
                verdict = f"STOPS WAITING: {sent:.0f} frames came without an ACK, the window is {args.window}"
            elif float(rows[-1][7]) > seconds * 500:
                verdict = "QUEUES: old frames came afterwards"
            else:
                verdict = "SKIPS: only fresh frames came afterwards"
            print(f"  -> {verdict}")
            rows.append(step(unit, "  calm again", 5))
    elif args.plan == "late":
        for ms in args.ms:
            unit.set_mode("late", ms / 1000)
            rows.append(step(unit, f"ACK {ms:g} ms late", (args.seconds or [15])[0], args.power))
    elif args.plan == "pace":
        for fps in args.fps:
            unit.set_mode("pace", fps)
            time.sleep(2)
            rows.append(step(unit, f"ACK at {fps:g} per s", (args.seconds or [60 if args.power else 20])[0], args.power))
    else:
        first = len(unit.frames)
        rows.append(step(unit, "steady", (args.seconds or [60])[0], args.power))
        unit.normal += unit.frames[first:]
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("plan", choices=["hold", "late", "pace", "steady"])
    parser.add_argument("--seconds", type=float, nargs="+")
    parser.add_argument("--ms", type=float, nargs="+", default=[0, 50, 100, 300, 0])
    parser.add_argument("--fps", type=float, nargs="+", default=[60, 30, 45, 30, 60])
    parser.add_argument("--version", default="1.6")
    parser.add_argument("--window", type=int, default=10)
    parser.add_argument("--still", action="store_true")
    parser.add_argument("--power", action="store_true")
    parser.add_argument("--port", type=int, default=5277)
    parser.add_argument("--identity", default="~/.tesmaps/headunit")
    args = parser.parse_args()
    if args.port == 5277:
        phone.require_phone()
        if phone.shell(f"dumpsys activity services {phone.APP} | grep -c ServiceRecord", check=False).strip() not in ("0", ""):
            raise SystemExit("tesmaps is running on the phone. Stop it there first: it holds the only connection.")
        phone.adb("forward", "tcp:5277", "tcp:5277")
    unit = HeadUnit(args)
    rows = []
    try:
        rows = run(unit, args)
    finally:
        unit.stop()
        if args.port == 5277:
            phone.adb("forward", "--remove", "tcp:5277", check=False)
        path = phone.out_dir("window") / f"{time.strftime('%Y%m%d-%H%M%S')}-{args.plan}-v{args.version}-w{args.window}.json"
        path.write_text(json.dumps({"args": vars(args), "ended": unit.ended, "frames": unit.frames}))
        if rows:
            print("\nTimes in ms. 'Age' is against the fastest frame of the calm time: 0 means fresh.")
            phone.table(rows, HEAD)
            print()
            by_size(unit)
        print(f"saved {path}")


if __name__ == "__main__":
    import signal
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    main()
