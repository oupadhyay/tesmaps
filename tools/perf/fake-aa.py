#!/usr/bin/env python3
"""
A stand-in for Android Auto on this Mac: speaks its protocol, plays a clip as if it drew it live, and has a window.

  fake-aa.py --port 18510 --clip .perf/clips/map-1080p60.annexb [--window skip|queue|deaf] [--log frames.jsonl]

--window  what it does with a frame while the head unit owes it all acknowledgements:
  skip    does not make it (measured on a Fairphone 4 for short delays)
  queue   makes it and sends it later (the bad case for us)
  deaf    skips for 300 ms, then sends without waiting (measured on the same phone for long delays)
A focus change restarts the stream with a keyframe 0.5 s later, as the real one does.
Each frame carries the time at which it was made (this machine's clock), so that whoever draws it knows its age.
The log has one line per frame, touch and restart. It serves one head unit after another until it is stopped.
"""
import argparse
import collections
import json
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import aap

RESTART_S = 0.5
DEAF_AFTER_S = 0.3


def read_clip(path):
    data, at, frames = Path(path).read_bytes(), 0, []
    while at < len(data):
        size = struct.unpack(">I", data[at + 1:at + 5])[0]
        frames.append((data[at] == 1, data[at + 5:at + 5 + size]))
        at += 5 + size
    return frames


def split_config(keyframe):
    """Android Auto sends SPS and PPS once, apart from the first keyframe."""
    at = keyframe.index(b"\0\0\1\x65") if b"\0\0\1\x65" in keyframe else keyframe.index(b"\0\0\1\x25")
    start = at - 1 if keyframe[at - 1] == 0 else at
    return keyframe[:start], keyframe[start:]


class FakeAndroidAuto:
    def __init__(self, link, clip, fps, window, log):
        self.link, self.clip, self.fps, self.window_mode, self.log = link, clip, fps, window, log
        self.config, first = split_config(clip[0][1])
        self.clip = [(True, first), *clip[1:]]
        self.permits = 0
        self.changed = threading.Condition()
        self.playing_from = None  # When the stream may start, or None while the head unit shows something else.
        self.over = False

    def run(self):
        link = self.link
        _, id, _ = link.receive()
        assert id == aap.VERSION_REQUEST, id
        link.send_plain(aap.VERSION_RESPONSE, struct.pack(">HHH", 1, 7, 0))
        link.handshake()
        channel, id, _ = link.receive()
        assert id == aap.AUTH_COMPLETE, id
        link.send(aap.CONTROL, aap.DISCOVERY_REQUEST, aap.proto((4, "fake phone")))
        threading.Thread(target=self.play, daemon=True).start()
        threading.Thread(target=self.ping, daemon=True).start()
        try:
            while True:
                channel, id, body = link.receive()
                if channel == aap.VIDEO:
                    self.on_video(id, aap.parse(body))
                elif channel == aap.INPUT and id == aap.INPUT_REPORT:
                    self.on_touch(aap.parse(body))
                elif channel == aap.CONTROL and id == aap.DISCOVERY_RESPONSE:
                    link.send(aap.VIDEO, aap.OPEN_REQUEST, aap.proto((1, 0), (2, aap.VIDEO)), control=True)
                    link.send(aap.INPUT, aap.OPEN_REQUEST, aap.proto((1, 0), (2, aap.INPUT)), control=True)
                    link.send(aap.VIDEO, aap.MEDIA_SETUP, aap.proto((1, 3)))
                elif channel == aap.CONTROL and id == aap.BYE_REQUEST:
                    link.send(aap.CONTROL, aap.BYE_RESPONSE)
                    return "goodbye"
        except (EOFError, OSError) as error:
            return f"UNCLEAN END ({error}): the real server would be deaf now"
        finally:
            with self.changed:
                self.over = True
                self.changed.notify_all()

    def on_video(self, id, fields):
        with self.changed:
            if id == aap.MEDIA_CONFIG:
                self.permits = self.size = fields[2][0]
            elif id == aap.MEDIA_ACK:
                self.permits = min(self.size, self.permits + fields.get(2, [1])[0])
                self.log("ack", permits=self.permits)
            elif id == aap.VIDEO_FOCUS:
                shown = fields[1][0] == 1
                if not shown:
                    self.playing_from = None
                    self.log("hidden")
                elif self.playing_from is None:
                    self.playing_from = time.monotonic() + RESTART_S
            self.changed.notify_all()

    def on_touch(self, fields):
        event = aap.parse(fields[3][0])
        points = [aap.parse(p) for p in event[1]]
        self.log("touch", action=event.get(3, [0])[0], x=points[0].get(1, [0])[0], y=points[0].get(2, [0])[0])

    def ping(self):
        while not self.over:
            try:
                self.link.send(aap.CONTROL, aap.PING_REQUEST, aap.proto((1, time.time_ns() // 1000)))
            except OSError:
                return
            time.sleep(1)

    def play(self):
        try:
            self.play_frames()
        except OSError:
            pass  # The reading thread says why it is over.

    def play_frames(self):
        session, waiting = 0, collections.deque()
        while not self.over:
            with self.changed:
                self.changed.wait_for(lambda: self.over or self.playing_from is not None)
                begin = self.playing_from
            if self.over:
                return
            time.sleep(max(0, begin - time.monotonic()))
            session += 1
            self.link.send(aap.VIDEO, aap.MEDIA_START, aap.proto((1, session), (2, 0)))
            self.link.send(aap.VIDEO, aap.CODEC_CONFIG, self.config)
            self.log("start")
            waiting.clear()
            next_frame = tick = 0
            full_since = None
            start = time.monotonic()
            while not self.over and self.playing_from == begin:
                tick += 1
                delay = start + tick / self.fps - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                made = time.time_ns() // 1000
                with self.changed:
                    free = self.permits > 0
                full_since = None if free else full_since or time.monotonic()
                deaf = self.window_mode == "deaf" and full_since and time.monotonic() - full_since > DEAF_AFTER_S
                if not (free or deaf) and self.window_mode != "queue":
                    # Never encoded, so the next one still follows from the last one that was sent.
                    self.log("withheld", ts=made)
                    continue
                key, data = self.clip[next_frame]
                next_frame = (next_frame + 1) % len(self.clip)
                waiting.append((made, key, data))
                while waiting and (deaf or self.permits > 0):
                    ts, key, data = waiting.popleft()
                    with self.changed:
                        self.permits = max(0, self.permits - 1)
                    self.link.send(aap.VIDEO, aap.MEDIA_DATA, struct.pack(">Q", ts) + data)
                    self.log("frame", ts=ts, key=key, size=len(data), waited=time.time_ns() // 1000 - ts)


def certificate(folder):
    """A throwaway one, as in the app's own tests."""
    folder.mkdir(parents=True, exist_ok=True)
    cert, key = folder / "headunit.crt", folder / "headunit.key"
    if not cert.exists():
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "3650", "-subj", "/CN=test",
                        "-keyout", str(key), "-out", str(cert)], check=True, capture_output=True)
    return cert, key


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--clip", required=True)
    parser.add_argument("--fps", type=float, default=60)
    parser.add_argument("--window", choices=["skip", "queue", "deaf"], default="skip")
    parser.add_argument("--identity", type=Path, default=Path(__file__).resolve().parents[2] / ".perf/fake-identity")
    parser.add_argument("--log")
    args = parser.parse_args()
    clip = read_clip(args.clip)
    context = aap.context(True, *certificate(args.identity))
    out = open(args.log, "w", buffering=1 << 16) if args.log else None
    lock = threading.Lock()

    def log(event, **values):
        if out:
            with lock:
                out.write(json.dumps({"event": event, "at": time.time_ns() // 1000, **values}) + "\n")

    server = socket.create_server(("127.0.0.1", args.port), backlog=1)
    print(f"fake Android Auto on {args.port}: {len(clip)} frames, {args.fps:g} fps, window '{args.window}'", flush=True)
    try:
        while True:
            link = aap.Link(server.accept()[0], context, True)
            end = FakeAndroidAuto(link, clip, args.fps, args.window, log).run()
            log("end", reason=end)
            print(f"session over: {end}", flush=True)
            link.close()
            if out:
                out.flush()
    except KeyboardInterrupt:
        pass
    finally:
        if out:
            out.close()


if __name__ == "__main__":
    import signal
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    main()
