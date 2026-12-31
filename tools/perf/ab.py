#!/usr/bin/env python3
"""
Compares states of the phone: power by rail, CPU by process, temperature, and what the Mac's Chrome gets to see.

  ab.py run move still still move              streams a moving and a still map, ABBA
  ab.py run idle                               the app is not running
  ab.py run wait                               the app is started, no car has connected yet
  ab.py run quickack-off quickack-on quickack-on quickack-off    one change since 0.4.1, with a moving 1080p map
  ab.py run flow-off flow-on flow-on flow-off
  ab.py run net-off net-on net-on net-off      the same for: flow quickack net queue touch outage heartbeat (needs 0.5.1)
  ab.py run all-off all-on all-on all-off      0.4.1's behaviour against all changes together
  ab.py run fps60 fps30 fps30 fps60            the same for the frame rate, and hint-off hint-on hint-efficient
  ab.py outage flow-off flow-on                real Android Auto, but the link is gone for 1 s, 5 s and 15 s
  ab.py show <file>.json                       prints a table again
  ab.py reset                                  puts all switches back to their defaults (each run does so at its end)

Each step: let the phone cool to the first step's temperature (at most --cool minutes, because tesmaps stops by itself
after 10 minutes without a car), connect Chrome, --settle s to warm up, then --seconds s of measuring. The phone's
screen is off, as on most of a drive.

It starts nothing on the phone and stops nothing there. Before: 'Start head unit server' in Android Auto, and 'Start
streaming' in tesmaps (not for 'idle'). The app says goodbye to Android Auto by itself a minute after Chrome left.
"""
import argparse
import json
import re
import statistics
import subprocess
import sys
import time
from pathlib import Path

import phone
import power

HERE = Path(__file__).resolve().parent
RECEIVER = f"{phone.APP}/.DebugTuningReceiver"
# Must be those of Flag in Tuning.kt: the changes since 0.4.1. All are off by default.
FLAGS = ("flow", "quickack", "net", "queue", "touch", "outage", "heartbeat")
# Must be the defaults of Tuning.kt. The app stores a switch, so a forgotten one would come along on the next drive.
DEFAULTS = {flag: "off" for flag in FLAGS} | {"cap": "off", "hint": "off", "fps": "0"}
SWITCHES = {f"{name}-{value}": {name: value} for name in (*FLAGS, "cap", "hint") for value in ("on", "off")}
SWITCHES |= {"hint-efficient": {"hint": "efficient"}, "all-off": {}, "all-on": {flag: "on" for flag in FLAGS}}
SWITCHES |= {f"fps{fps}": {"fps": str(fps % 60)} for fps in (60, 45, 30, 20)}
APP_STOPPED, APP_WAITS = "idle", "wait"
STATES = [APP_STOPPED, APP_WAITS, "move", "still", *SWITCHES]


def switch(state=None):
    """Sets one switch and all others to their defaults, so that two states never differ by more than one."""
    want = DEFAULTS | (SWITCHES[state] if state else {})
    extras = " ".join(f"--es {k} {v}" for k, v in want.items())
    answer = phone.shell(f"am broadcast -n {RECEIVER} {extras}", check=False)
    got = dict(pair.split("=") for pair in re.findall(r"\w+=[\w.]+", answer.partition("data=")[2]))
    wrong = [k for k, v in want.items() if got.get(k) != v]
    if wrong:
        raise SystemExit(f"The app did not take {', '.join(wrong)}. Is it a debug build of 0.5.1 or newer?\n{answer.strip()}")
    print("  switches: " + " ".join(f"{k}={v}" for k, v in got.items()))


def samples(start, end):
    """What the app itself wrote in its log during these seconds (this Mac's clock)."""
    # The app writes a sample every 5 s and keeps routine lines back for up to 10 s.
    time.sleep(max(0, end + 16 - time.time()))
    ahead = int(phone.shell("date +%s%3N")) - time.time() * 1000
    folder = f"/sdcard/Android/data/{phone.APP}/files/telemetry"
    text = phone.shell(f'cd {folder} && tail -c 1500000 "$(ls -t *.jsonl | head -1)"', check=False)
    lines = []
    for line in text.splitlines():
        try:
            lines.append(json.loads(line))
        except ValueError:
            pass  # The first line is cut.
    # Each sample tells about the 5 s before it.
    return [x for x in lines if x.get("kind") == "sample" and start * 1000 + 5000 <= x["tsMs"] - ahead <= end * 1000 + 1000]


def app_numbers(lines):
    """The gaps between Android Auto's frames as the phone gets them, before any radio: medians of the 5 s samples."""
    gaps = [x["sourceFrameGapMs"] for x in lines if x.get("sourceFrameGapMs")]
    if not gaps:
        return {}
    middle = lambda values: statistics.median(values) if values else None  # noqa: E731
    rows = {f"source gap {k} ms": middle([g[k] for g in gaps]) for k in ("p50", "p95", "max")}
    rows["source gap max ms, worst"] = max(g["max"] for g in gaps)
    rows["Android Auto fps"] = middle([x["videoEncodedFps"] for x in lines])
    rows["Mbit/s"] = middle([x["videoBitrateKbps"] / 1000 for x in lines])
    rows["picture lines"] = middle([x["videoHeight"] for x in lines])
    rows["app CPU ms/s, own count"] = middle([x["cpuMsPerSec"] for x in lines if x.get("cpuMsPerSec") is not None])
    rows["delivery ms p95"] = middle([x["videoDeliveryMs"]["p95"] for x in lines if isinstance(x.get("videoDeliveryMs"), dict)])
    return {k: v for k, v in rows.items() if v is not None}


def cool(limit, minutes):
    end = time.time() + minutes * 60
    while True:
        now = phone.thermal()
        if now["status"] == 0 and now["skin"] <= limit or time.time() > end:
            if now["skin"] > limit:
                print(f"  ! starts at {now['skin']} C, warmer than the first step")
            return now
        time.sleep(15)


def car(seconds, name, *options):
    out = phone.out_dir("ab") / f"{name}-car.json"
    process = subprocess.Popen(["node", str(HERE / "car.mjs"), "--phone", "--seconds", str(seconds), "--out", str(out), *options],
                               stdout=subprocess.PIPE, text=True)
    if "playing" not in (process.stdout.readline() or ""):
        process.wait()
        raise SystemExit("The page shows no moving picture. See the error above; Android Auto's server may need a restart on the phone.")
    return process, out


def seen(out, start, end):
    """What was drawn while the power was recorded. The map moves all the time, so each gap over 200 ms is a freeze."""
    draws = [(ts / 1000, at) for ts, at in json.loads(out.read_text())["draws"] if start <= at / 1000 < end]
    gaps = sorted(b[1] - a[1] for a, b in zip(draws, draws[1:])) or [0]
    clock = [b[0] - a[0] for a, b in zip(draws, draws[1:])] or [0]
    return {"drawn fps": len(draws) / (end - start), "gap p95 ms": gaps[int(len(gaps) * .95)], "gaps over 200 ms": sum(g > 200 for g in gaps),
            "source clock p50 ms": statistics.median(clock)}


def step(state, index, args, first_skin):
    print(f"{index}. {state}", flush=True)
    if (state == APP_STOPPED) == phone.streaming():
        raise SystemExit("Stop tesmaps on the phone first." if state == APP_STOPPED else "Tap 'Start streaming' in tesmaps on the phone first.")
    phone.shell("input keyevent 223")  # Screen off. Does nothing if it is off.
    before = cool(first_skin + 1 if first_skin else 99, args.cool)
    name = f"{time.strftime('%Y%m%d-%H%M%S')}-{index}-{state}"
    process = None
    if state not in (APP_STOPPED, APP_WAITS):
        if state in SWITCHES:
            switch(state)
            if state.startswith(("flow", "all")):
                time.sleep(4)  # Its window needs a new session with Android Auto. The others work at once.
        process, out = car(args.settle + args.seconds + 15, name, "--still" if state == "still" else "--move")
    time.sleep(args.settle)
    start = time.time()
    result = power.record(name, args.seconds)
    end = min(time.time(), start + args.seconds)
    result |= {"state": state, "skinStart": before["skin"]}
    if process:
        if process.wait():
            raise SystemExit("Chrome lost the phone during the step.")
        result["car"] = seen(out, start, end)
        result["app"] = app_numbers(samples(start, end))
    return result


def flat(result):
    rows = {f"{k}, mW": v for k, v in result["groups"].items()}
    rows |= {f"{k}, CPU ms/s": v["ms"] for k, v in result["processes"].items()}
    rows |= {f"{k}, Mcycles/s": result["processes"][k]["mcycles"] for k in ("tesmaps", "Android Auto") if k in result["processes"]}
    rows["all CPU, ms/s"] = result["cpuMsPerSecond"]
    rows |= result.get("app", {})
    rows |= {f"Chrome: {k}": v for k, v in result.get("car", {}).items()}
    fps = result.get("car", {}).get("drawn fps")
    if fps:
        rows["tesmaps, CPU us per frame"] = result["processes"].get("tesmaps", {"ms": 0})["ms"] * 1000 / fps
    rows["skin C, start"], rows["skin C, end"] = result["skinStart"], result["after"]["skin"]
    rows["thermal status, end"] = result["after"]["status"]
    return rows


def show(results):
    """The mean of each state with half the range of its runs; the change is from the first state to the last."""
    states = list(dict.fromkeys(r["state"] for r in results))
    runs = {s: [flat(r) for r in results if r["state"] == s] for s in states}
    rows = []
    for key in dict.fromkeys(k for r in results for k in flat(r)):
        means, cells = [], []
        for state in states:
            values = [r[key] for r in runs[state] if r.get(key) is not None]
            means.append(statistics.mean(values) if values else None)
            cells.append("-" if not values else f"{means[-1]:.1f}" + (f" ±{(max(values) - min(values)) / 2:.1f}" if len(values) > 1 else ""))
        a, b = means[0], means[-1]
        change = f"{(b - a) / a * 100:+.0f}%" if len(states) > 1 and a and b is not None and not key.startswith(("skin", "thermal")) else ""
        rows.append([key, *cells, change])
    phone.table(rows, ["", *states, "change"])
    print("\nThe rails do not count the charger. ± is half the distance between the runs: a smaller change than that is noise.")


def outage(args):
    """Real Android Auto and the real app, with the link cut on this Mac."""
    host = phone.app_address()
    rows = []
    for state in args.states:
        if state in SWITCHES:
            switch(state)
            time.sleep(4)
        seconds = 90
        relay = subprocess.Popen([sys.executable, str(HERE / "relay.py"), "--listen", "18520", "--to", f"{host}:4433", "--tcp-listen", "18530",
                                  "--tcp-to", f"{host}:8443", "--radio", "clean", "--seconds", str(seconds), "--outage", "15:1", "30:5", "50:15"],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        try:
            relay.stdout.readline()
            process, out = car(seconds, f"{time.strftime('%Y%m%d-%H%M%S')}-outage-{state}", "--move", "--relay", "18520:18530")
            relay.stdin.write("go\n")
            relay.stdin.flush()
            link = json.loads(relay.stdout.readline())
            process.wait()
        finally:
            relay.terminate()
        draws = json.loads(out.read_text())["draws"]
        ages = [at - ts / 1000 for ts, at in draws]
        fastest = sorted(ages)[len(ages) // 100]
        for start, end in link["away"]:
            after = [(ts / 1000, at) for ts, at in draws if at >= end]
            # Fresh: as quick through the link as the quick ones of this run, not left over from before the outage.
            fresh = next((at - end for ts, at in after if at - ts - fastest < 100), None)
            first = after[0][1] - end if after else None
            rows.append([state, f"{(end - start) / 1000:.0f}", *("-" if v is None else f"{v:.0f}" for v in (first, fresh))])
    phone.table(rows, ["", "link gone, s", "first picture after, ms", "fresh picture after, ms"])


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["run", "outage", "show", "reset"])
    parser.add_argument("states", nargs="*")
    parser.add_argument("--seconds", type=int, default=90)
    parser.add_argument("--settle", type=int, default=45)
    parser.add_argument("--cool", type=float, default=6)
    args = parser.parse_args()
    if args.command == "show":
        return show(json.loads(Path(args.states[0]).read_text()))
    if not args.states and args.command != "reset":
        parser.error("give the states")
    unknown = [s for s in args.states if s not in STATES]
    if unknown:
        raise SystemExit(f"Unknown: {', '.join(unknown)}. There are: {', '.join(STATES)}")
    phone.require_phone()
    if args.command == "reset":
        return switch()
    if args.command == "outage":
        try:
            return outage(args)
        finally:
            if any(s in SWITCHES for s in args.states):
                switch()
    results = []
    path = phone.out_dir("ab") / f"{time.strftime('%Y%m%d-%H%M%S')}-{'-'.join(dict.fromkeys(args.states))}.json"
    try:
        for index, state in enumerate(args.states, 1):
            results.append(step(state, index, args, results[0]["skinStart"] if results else None))
            path.write_text(json.dumps(results, indent=1))  # A cable that slips costs one step, not all.
    finally:
        if results:
            print()
            show(results)
            print(f"saved {path}")
        if any(s in SWITCHES for s in args.states):
            switch()


if __name__ == "__main__":
    main()
