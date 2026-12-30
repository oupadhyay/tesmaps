#!/usr/bin/env python3
"""
Makes the clip that the rig plays: a drawn city map that turns and slides under the car, 1080p60, about 8 Mbit/s,
one keyframe in 40 s and no B-frames, as Android Auto sends it. Format: repeated [keyframe u8][length u32 BE][Annex-B].

  make-clip.py [--seconds 40] [--lines 1080]      writes .perf/clips/map-<lines>p60.annexb once
"""
import argparse
import random
import re
import struct
import subprocess
from pathlib import Path


def city(size, seed=1):
    """Blocks, parks, roads and labels as an SVG-free PPM: small, sharp shapes cost bits as a real map does."""
    rng = random.Random(seed)
    rows = [bytearray(b"\x26\x2b\x33" * size) for _ in range(size)]

    def fill(x, y, w, h, color):
        for row in rows[max(0, y):min(size, y + h)]:
            row[max(0, x) * 3:min(size, x + w) * 3] = bytes(color) * (min(size, x + w) - max(0, x))

    for _ in range(2600):
        shade = rng.randrange(40, 74)
        fill(rng.randrange(size), rng.randrange(size), rng.randrange(20, 110), rng.randrange(20, 110), (shade, shade + 4, shade + 12))
    for _ in range(60):
        fill(rng.randrange(size), rng.randrange(size), rng.randrange(80, 300), rng.randrange(80, 300), (30, 62, 46))
    for at in range(0, size, 160):
        wide = 14 if at % 640 else 34
        fill(at + rng.randrange(-20, 20), 0, wide, size, (92, 100, 118))
        fill(0, at + rng.randrange(-20, 20), size, wide, (92, 100, 118))
    for _ in range(900):  # labels: short runs of dots
        x, y = rng.randrange(size - 120), rng.randrange(size - 12)
        for letter in range(rng.randrange(4, 14)):
            for _ in range(9):
                fill(x + letter * 9 + rng.randrange(7), y + rng.randrange(11), 2, 2, (210, 214, 222))
    return b"P6 %d %d 255\n" % (size, size) + b"".join(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--seconds", type=int, default=40)
    parser.add_argument("--lines", type=int, default=1080)
    args = parser.parse_args()
    folder = Path(__file__).resolve().parents[2] / ".perf/clips"
    folder.mkdir(parents=True, exist_ok=True)
    out = folder / f"map-{args.lines}p60.annexb"
    if out.exists():
        return print(out)
    picture = folder / "city.ppm"
    picture.write_bytes(city(3200))
    width = args.lines * 16 // 9
    move = f"rotate=a=0.35*sin(t/5):ow=2600:oh=2600,crop={width}:{args.lines}:x='(iw-ow)/2+300*sin(t/3)':y='(ih-oh)/2+500*sin(t/4)'"
    raw = folder / "clip.h264"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-loop", "1", "-framerate", "60", "-i", str(picture), "-t", str(args.seconds),
                    "-vf", move + ",format=yuv420p", "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency", "-profile:v", "baseline",
                    "-threads", "3", "-x264-params", f"keyint={args.seconds * 60}:scenecut=0:aud=0:slices=1:sliced-threads=0",
                    "-b:v", "8M", "-maxrate", "12M", "-bufsize", "3M", "-f", "h264", str(raw)], check=True)
    # One slice per picture, so each slice NAL ends a frame; SPS, PPS and SEI belong to the slice after them.
    data = raw.read_bytes()
    starts = [m.start() - (1 if m.start() and data[m.start() - 1] == 0 else 0) for m in re.finditer(b"\0\0\1", data)] + [len(data)]
    frames, pending, key = [], b"", False
    for begin, end in zip(starts, starts[1:]):
        nal = data[begin:end]
        kind = nal[nal.index(b"\0\0\1") + 3] & 0x1F
        if kind == 6:
            continue
        pending += nal
        key |= kind == 5
        if kind in (1, 5):
            frames.append((key, pending))
            pending, key = b"", False
    out.write_bytes(b"".join(struct.pack(">BI", k, len(f)) + f for k, f in frames))
    raw.unlink()
    picture.unlink()
    print(f"{out}: {len(frames)} frames, {sum(k for k, _ in frames)} keyframes, {out.stat().st_size * 8 / args.seconds / 1e6:.1f} Mbit/s")


if __name__ == "__main__":
    main()
