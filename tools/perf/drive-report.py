#!/usr/bin/env python3
"""Turns the phone's session logs into one table, a column per drive. Reads logs of every version.

  drive-report.py                          the drives of 2026-12-26 and 2026-12-28 (the base for all comparisons)
  drive-report.py <file or folder> ...     these logs, for example the next drive
  drive-report.py --base <file or folder>  the base drives first, then these
  --md   as Markdown      --min <minutes>  shorter sessions are left out (default 10)

Pull the logs of the phone with: phone-logs.sh. They hold no places and no codes, but keep them out of git all the same.
"""
import argparse
import json
from collections import defaultdict
from pathlib import Path

BASE = [Path.home() / "Downloads/tesmaps-logs-2026-12-26/telemetry", Path.home() / "Downloads/tesmaps-logs-2026-12-29/telemetry"]
LEVELS = ["none", "light", "moderate", "severe", "critical", "emergency", "shutdown"]
SAMPLE_S = 5  # The phone writes one sample in this time.


def percentile(values, share):
    values = sorted(values)
    return values[min(len(values) - 1, int(share * len(values)))] if values else None


def steps(values):
    """The page counts from zero again after a reload, so add up the steps."""
    total, last = 0, None
    for value in values:
        if last is not None:
            total += value - last if value >= last else value
        last = value
    return total


def read(path):
    for line in path.read_text(errors="replace").splitlines():
        try:
            yield json.loads(line)
        except ValueError:
            pass  # The phone may have died while it wrote the last line.


def battery_per_hour(samples):
    """
    Percent per hour over the stretches on battery and their minutes, None if they were under 10 minutes. A slow charger counts as 'not
    charging' in Android, so a stretch in which the level rose was not on battery and is left out.
    """
    stretches = []
    for s in samples:
        if stretches and not s["batteryCharging"] and s["tsMs"] - stretches[-1][-1]["tsMs"] < 60_000:
            stretches[-1].append(s)
        elif not s["batteryCharging"]:
            stretches.append([s])
    falling = [x for x in stretches if x[-1]["batteryPct"] <= x[0]["batteryPct"]]
    used = sum(x[0]["batteryPct"] - x[-1]["batteryPct"] for x in falling)
    seconds = sum(x[-1]["tsMs"] - x[0]["tsMs"] for x in falling) / 1000
    return (used / seconds * 3600, seconds / 60) if seconds > 600 else None


def session(path):
    lines = list(read(path))
    samples = [x for x in lines if x.get("kind") == "sample" and x.get("clientConnected")]
    pages = [dict(x["data"], tsMs=x["tsMs"]) for x in lines if x.get("event") == "browser_telemetry" and "data" in x]
    events = [x for x in lines if x.get("kind") == "event"]
    if not samples or not pages:
        return None
    minutes = len(samples) * SAMPLE_S / 60
    start = next((x.get("data") or {} for x in events if x.get("event") == "session_start"), {})
    page_minutes = len(pages) / 60

    # A still map gives no frames, so a second without a new picture is only a fault if Android Auto was sending.
    sent = {round(s["tsMs"] / 5000): s.get("videoEncodedFps") or 0 for s in samples}
    still = lost = 0
    for before, now in zip(pages, pages[1:]):
        if "drawnTotal" in now and now["tsMs"] - before["tsMs"] < 5000 and now["drawnTotal"] == before.get("drawnTotal"):
            seconds = (now["tsMs"] - before["tsMs"]) / 1000
            still += seconds
            at = round(now["tsMs"] / 5000)
            if min(sent.get(at, 0), sent.get(at + 1, 0)) >= 10:
                lost += seconds
    gone, left_at = 0, None
    for e in events:
        if e.get("event") == "client_disconnected":
            left_at = e["tsMs"]
        elif e.get("event") == "client_connected" and left_at:
            # Longer than this, and the car was parked.
            gone += (e["tsMs"] - left_at) / 1000 if e["tsMs"] - left_at < 120_000 else 0
            left_at = None

    received, drawn = (steps([p[k] for p in pages if k in p]) for k in ("rxTotal", "drawnTotal"))
    if not received:
        received, drawn = sum(p.get("rxFps") or 0 for p in pages), sum(p.get("renderFps") or 0 for p in pages)
    rtt = [p["rttMs"] for p in pages if p.get("rttMs") is not None]
    delay = [p["bufferDelayMs"] for p in pages if p.get("bufferDelayMs") is not None]
    gaps = [p["arrivalGapMs"]["max"] for p in pages if p.get("arrivalGapMs")]
    touch = [p["touchSendMs"]["p95"] for p in pages if isinstance(p.get("touchSendMs"), dict)]
    levels = defaultdict(list)
    for s in samples:
        if s.get("thermalStatus") is not None:
            levels[s["thermalStatus"]].append(s.get("videoEncodedFps") or 0)

    battery = battery_per_hour(samples)
    rows = {
        "app version": str(start.get("appVersion", "?")).split(" ")[0],
        "minutes with a car": minutes,
        "resolution (lines)": "/".join(str(h) for h in sorted({s["videoHeight"] for s in samples if s.get("videoHeight")})),
        "freezes per minute": steps([p["freezes"] for p in pages if "freezes" in p]) / page_minutes if any("freezes" in p for p in pages) else None,
        "s without a new picture": still if any("drawnTotal" in p for p in pages) else None,
        "  while Android Auto was sending": lost if any("drawnTotal" in p for p in pages) else None,
        "s disconnected, then back": gone,
        "not drawn %": 100 * max(0, received - drawn) / received if received else None,
        "RTT ms p50": percentile(rtt, .5), "RTT ms p95": percentile(rtt, .95), "RTT ms p99": percentile(rtt, .99),
        "buffer delay ms p50": percentile(delay, .5), "buffer delay ms p95": percentile(delay, .95),
        "worst arrival gap in a second, ms p50": percentile(gaps, .5), "worst arrival gap in a second, ms p95": percentile(gaps, .95),
        "touch send ms p95, median": percentile(touch, .5),
        "frames refused, queue full": max((s.get("videoDropsQueueFullTotal") or 0 for s in samples), default=0),
        "frames refused until a keyframe": max((s.get("videoDropsUntilKeyframeTotal") or 0 for s in samples), default=0),
        "keyframes asked by the page": sum(e.get("event") == "idr_request" for e in events),
        "Mbit/s median, picture moving": (percentile([s["videoBitrateKbps"] for s in samples if (s.get("videoEncodedFps") or 0) >= 15], .5) or 0) / 1000,
        "app memory MB (PSS)": percentile([s["pssMb"] for s in samples if s.get("pssMb")], .5),
        "battery % per hour (minutes on battery)": battery and f"{battery[0]:.1f} ({battery[1]:.0f})",
    }
    for level in range(5):
        fps = levels.get(level, [])
        moving = [f for f in fps if f >= 15]
        rows[f"heat {level} ({LEVELS[level]}): minutes"] = len(fps) * SAMPLE_S / 60 if levels else None
        rows[f"heat {level} fps, moving, p50 / p90"] = f"{percentile(moving, .5):.0f} / {percentile(moving, .9):.0f}" if moving else None
    # What a newer app measures itself appears here without a change to this script.
    extra = next((x for x in reversed(lines) if x.get("kind") == "session_summary"), {})
    return rows | {f"own summary: {k}": v for k, v in extra.items() if k.startswith(("flow", "window", "held", "cap", "restart")) and v is not None}


def text(value):
    if value is None:
        return "-"
    if isinstance(value, float):
        return f"{value:.0f}" if abs(value) >= 100 else f"{value:.1f}"
    return str(value)


def files_of(paths):
    for path in paths:
        yield from sorted(path.glob("*.jsonl")) if path.is_dir() else [path]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("logs", nargs="*", type=Path)
    parser.add_argument("--base", action="store_true")
    parser.add_argument("--md", action="store_true")
    parser.add_argument("--min", type=float, default=10)
    args = parser.parse_args()
    drives = {}
    for path in files_of((BASE if args.base or not args.logs else []) + args.logs):
        found = session(path)
        if found and found["minutes with a car"] >= args.min:
            # The name has the UTC start time.
            stamp = path.stem.removeprefix("tesmaps-session-")
            drives[f"{stamp[:4]}-{stamp[4:6]}-{stamp[6:8]} {stamp[9:11]}:{stamp[11:13]}Z"] = found
    if not drives:
        raise SystemExit("No session with a car in these logs")
    head = ["", *drives]
    rows = [[key, *[text(d.get(key)) for d in drives.values()]] for key in dict.fromkeys(k for d in drives.values() for k in d)]
    if args.md:
        print("| " + " | ".join(head) + " |\n|" + "---|" * len(head))
        for row in rows:
            print("| " + " | ".join(cell.strip() for cell in row) + " |")
    else:
        import phone
        phone.table(rows, head)


if __name__ == "__main__":
    main()
