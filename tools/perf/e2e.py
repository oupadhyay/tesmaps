#!/usr/bin/env python3
"""
The whole way from Android Auto to the car's screen, on this Mac, without a phone. Before and after with one command.

  e2e.py compare 5210d32 <worktree or commit> [--radio hold lossy] [--seeds 1 2 3] [--seconds 60]
  e2e.py run <worktree or commit> [--radio lossy] [--seed 1] [--outage 20:5] [--window skip] [--no-flow]
  e2e.py outage 5210d32 <worktree or commit>       what happens after 1 s, 5 s and 15 s without a link

  fake-aa.py -> AapSession (Kotlin) -> Rust server -> relay.py (radio model) -> real Chrome with the real page

A commit is copied to .perf/trees and built there, a worktree as it is on disk now (tracked files). The runner that ties
the parts together is always the one of this folder, so both sides are measured with the same instrument. Android Auto's
frames carry this machine's clock; a hook in Chrome notes when each one is given to the canvas. The display's own delay
comes on top and is the same for both.

Not in here: the phone's service (heat rules, keyframe on connect, the credit list are copied in short in the runner),
its processor, its Wi-Fi, and Android Auto itself. --window says how the stand-in acts while its window is full:
skip, queue or deaf, see fake-aa.py. Seeds 101-103 are held back for the last check.
"""
import argparse
import fcntl
import json
import math
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import phone

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SDK = str(phone.SDK)
JAVA = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
SECRET = "TESMAPS1"  # The runner's own test code, not a phone's.


def git(tree, *args):
    return subprocess.run(["git", "-C", str(tree), *args], check=True, capture_output=True, text=True).stdout.strip()


def sources(target):
    """Copies the sources of a commit or a worktree to .perf/trees. Returns (name, folder)."""
    if Path(target).expanduser().is_dir():
        tree = Path(target).expanduser().resolve()
        # Makes a commit object of the edited files. The worktree, its index and its stash list stay as they are.
        commit = git(tree, "stash", "create") or git(tree, "rev-parse", "HEAD")
        name = tree.name
        if commit != git(tree, "rev-parse", "HEAD"):
            name += "+edits"
            new = git(tree, "ls-files", "--others", "--exclude-standard", "android", "native", "web")
            if new:
                print(f"! files that git does not know yet are left out: {' '.join(new.split())}")
    else:
        tree, commit = ROOT, git(ROOT, "rev-parse", target)
        name = commit[:7]
    folder = phone.out_dir("trees") / git(tree, "rev-parse", "--short", f"{commit}^{{tree}}")
    if not folder.exists():
        part = folder.with_suffix(".part")
        shutil.rmtree(part, ignore_errors=True)
        part.mkdir()
        archive = subprocess.Popen(["git", "-C", str(tree), "archive", commit], stdout=subprocess.PIPE)
        subprocess.run(["tar", "-x", "-C", str(part)], stdin=archive.stdout, check=True)
        part.rename(folder)
    return name, folder


def build(target):
    """[target] is a commit or a worktree, and may end with the flags to turn on: HEAD@net,touch or HEAD@ for none."""
    target, has_flags, flags = target.partition("@")
    name, tree = sources(target)
    env = os.environ | {"JAVA_HOME": JAVA, "ANDROID_HOME": SDK, "CARGO_TARGET_DIR": str(phone.out_dir("cargo-target"))}

    def step(what, command, cwd, **extra):
        started = time.time()
        log = phone.out_dir("build") / f"{tree.name}-{what}.log"
        with open(log, "w") as out:
            if subprocess.run(command, cwd=cwd, env=env | extra, stdout=out, stderr=subprocess.STDOUT).returncode:
                raise SystemExit(f"The {what} build of {name} failed, see {log}")
        print(f"built {what} of {name} in {time.time() - started:.0f} s", flush=True)

    library = tree / "out/libtesmaps_wt.dylib"
    if not library.exists():
        step("rust", ["cargo", "build", "--release", "-j", "3", "-p", "tesmaps-wt"], tree / "native/tesmaps-wt")
        library.parent.mkdir(exist_ok=True)
        shutil.copy(phone.OUT / "cargo-target/release/libtesmaps_wt.dylib", library)
    if not (tree / "web/dist/index.html").exists():
        if (tree / "web/pnpm-lock.yaml").read_bytes() != (ROOT / "web/pnpm-lock.yaml").read_bytes():
            print("! other web dependencies than in this worktree: the page is built with this worktree's")
        (tree / "web/node_modules").symlink_to(ROOT / "web/node_modules")
        step("web", ["npm", "run", "-s", "build"], tree / "web")
    # This folder's runner, on that tree's libraries. Gradle does nothing if it is current.
    shutil.rmtree(tree / "tools/desktop-runner/src", ignore_errors=True)
    shutil.copytree(ROOT / "tools/desktop-runner", tree / "tools/desktop-runner", dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns("build"))
    step("kotlin", ["./gradlew", "-q", ":desktop-runner:installDist", "--max-workers=3"], tree)
    return (f"{name}@{flags or 'none'}" if has_flags else name), tree, flags if has_flags else None


CLOCK_DRIFT_MS = 50


def slept():
    """Seconds this Mac has slept since it started: the monotonic clock stops during sleep, the other one doesn't."""
    return time.time() - time.monotonic()


class Rig:
    """Starts the parts in order and stops them in the other order, also after an error."""

    def __init__(self):
        self.parts = []

    def start(self, command, log, **options):
        process = subprocess.Popen([str(c) for c in command], stdin=subprocess.PIPE, stdout=subprocess.PIPE if log is None else open(log, "w"),
                                   stderr=subprocess.STDOUT if log else None, text=True, **options)
        self.parts.append(process)
        return process

    def __enter__(self):
        return self

    def __exit__(self, *_):
        for process in reversed(self.parts):
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(5)
                except subprocess.TimeoutExpired:
                    process.kill()


def cpu_seconds(pid):
    minutes, seconds = subprocess.run(["ps", "-o", "time=", "-p", str(pid)], capture_output=True, text=True).stdout.strip().rsplit(":", 1)
    return int(minutes.split(":")[-1]) * 60 + float(seconds)


def wait_for(text, log, seconds=20):
    end = time.time() + seconds
    while time.time() < end:
        if text in log.read_text():
            return
        time.sleep(0.1)
    raise SystemExit(f"'{text}' never came, see {log}")


def run(name, tree, flags, args, radio, seed, outages=(), seconds=None):
    seconds = seconds or args.seconds
    stamp = time.strftime("%H%M%S")
    folder = phone.out_dir("e2e") / f"{time.strftime('%Y%m%d')}-{stamp}-{name}-{radio}{seed}{'-outage' if outages else ''}"
    folder.mkdir(parents=True)
    fake, udp_car, udp_phone, tcp_car, tcp_phone = (args.port_base + n for n in (10, 20, 21, 30, 31))
    clip = subprocess.run([sys.executable, HERE / "make-clip.py"], check=True, capture_output=True, text=True).stdout.split(":")[0].strip()
    runner_args = [*(["--no-flow"] if args.no_flow else []), *(["--max-fps", args.max_fps] if args.max_fps else []),
                   *(["--flags", flags] if flags is not None else [])]
    with Rig() as rig:
        rig.start([sys.executable, HERE / "fake-aa.py", "--port", fake, "--clip", clip, "--window", args.window, "--log", folder / "source.jsonl"],
                  folder / "source.log")
        wait_for("fake Android Auto", folder / "source.log")
        server = rig.start([tree / "tools/desktop-runner/build/install/desktop-runner/bin/desktop-runner", "--android-auto", fake,
                            "--identity", phone.OUT / "fake-identity", "--web", tree / "web/dist", "--port", tcp_phone, "--udp", udp_phone, *runner_args],
                           folder / "server.log", env=os.environ | {"JAVA_HOME": JAVA, "JAVA_OPTS": f"-Djava.library.path={tree / 'out'}"})
        wait_for("open http", folder / "server.log")
        relay = rig.start([sys.executable, HERE / "relay.py", "--listen", udp_car, "--to", udp_phone, "--tcp-listen", tcp_car, "--tcp-to", tcp_phone,
                           "--radio", radio, "--seed", seed, "--seconds", seconds, "--outage", *outages], None)
        assert relay.stdout.readline().strip() == "ready"
        car = rig.start(["node", HERE / "car.mjs", "--url", f"http://localhost:{tcp_car}/#code={SECRET}&host=127.0.0.1&port={udp_car}",
                         "--seconds", seconds, "--taps", "--wait-for-go", "--out", folder / "car.json", *(["--headed"] if args.headed else [])], None)
        first = car.stdout.readline()
        if "playing" not in first:
            raise SystemExit(f"The page shows no picture, see {folder}")
        time.sleep(2)  # The page's pacer settles.
        awake = slept()
        cpu = cpu_seconds(server.pid)
        for part in (relay, car):
            part.stdin.write("go\n")
            part.stdin.flush()
        link = json.loads(relay.stdout.readline())
        cpu = cpu_seconds(server.pid) - cpu
        car.stdout.readline()
        car.wait(20)
        server.stdin.write("q\n")  # Says goodbye to Android Auto.
        server.stdin.flush()
        server.wait(10)
        if abs(slept() - awake) > 0.5:
            raise SystemExit("This Mac slept during the run, so its numbers mean nothing. Open the lid and use caffeinate -s.")
    result = measure(folder, link, cpu)
    (folder / "result.json").write_text(json.dumps(result | {"name": name, "radio": radio, "seed": seed}, indent=1))
    return result


def percentile(values, share):
    return values[min(len(values) - 1, int(len(values) * share))] if values else math.nan


def staleness(events, begin, end):
    """At each ms from begin to end: how old is the newest picture on the screen? [events] are (shown at, made at)."""
    events = sorted(events)
    result, newest, at = [], None, 0
    for ms in range(int(begin), int(end)):
        while at < len(events) and events[at][0] <= ms:
            newest = max(newest or 0, events[at][1])
            at += 1
        if newest is not None:
            result.append(ms - newest)
    return sorted(result)


def ideal(away, begin, end, fps=60, link_ms=2.5):
    """The same if each picture were on the screen the moment the radio lets it through. No software does better."""
    period = 1000 / fps
    result = []
    for ms in range(int(begin), int(end)):
        until = next((a for a, b in away if a <= ms < b), ms)
        result.append(ms - begin - max(0, math.floor((until - begin - link_ms) / period) * period))
    return sorted(result)


def measure(folder, link, cpu):
    source = [json.loads(line) for line in open(folder / "source.jsonl")]
    car = json.loads((folder / "car.json").read_text())
    begin, end = link["startMs"], link["startMs"] + link["seconds"] * 1000 - 500  # The last frames are still on their way.
    away = [a for a in link["away"] if a[0] < end]
    draws = sorted((at, ts / 1000) for ts, at in car["draws"])
    shown = [d for d in draws if begin <= d[0] < end]
    drawn = {ts for _, ts in draws}
    made = [f["ts"] / 1000 for f in source if f["event"] == "frame" and begin <= f["ts"] / 1000 < end]
    ages = sorted(at - ts for at, ts in shown)
    stale, best = staleness(shown, begin, end), ideal(away, begin, end)
    gaps = [b[0] - a[0] for a, b in zip(shown, shown[1:])]
    # A long time without the radio must show as a freeze. Only what goes beyond that is ours.
    unavoidable = sum(b - a > 200 for a, b in away)

    recover = []
    for start, stop in away:
        if stop - start >= 200 and stop < end - 3000:
            fresh = next((at for at, ts in draws if at >= stop and ts >= stop - 20), None)
            steady = next((draws[i][0] for i in range(len(draws) - 12) if draws[i][0] >= stop and draws[i + 12][0] - draws[i][0] < 300), None)
            recover.append({"away": round(stop - start), "fresh": fresh and round(fresh - stop), "steady": steady and round(steady - stop)})

    downs = [(t["at"] / 1000) for t in source if t["event"] == "touch" and t["action"] == 0]
    there, back = [], []
    for down in car["downs"]:
        # The page's clock can drift a few ms from this Mac's, so an arrival can seem to come before its tap. Taps are 700 ms apart.
        arrived = next((t for t in downs if t >= down - CLOCK_DRIFT_MS), None)
        if arrived is None or arrived - down > 5000:
            continue
        there.append(arrived - down)
        answer = next((at for at, ts in draws if ts >= arrived), None)
        if answer:
            back.append(answer - down)
    page_cpu = car["cpuMsPerSecond"]
    long = [r for r in recover if r["fresh"] is not None]
    return {
        "drawnFps": len(shown) / (end - begin) * 1000,
        "ageP50": percentile(ages, .5), "ageP95": percentile(ages, .95), "ageP99": percentile(ages, .99),
        "staleP50": percentile(stale, .5), "staleP95": percentile(stale, .95), "staleP99": percentile(stale, .99),
        "idealP50": percentile(best, .5), "idealP95": percentile(best, .95), "idealP99": percentile(best, .99),
        "excessP99": percentile(stale, .99) - percentile(best, .99),
        "freezesPerMin": sum(g > 200 for g in gaps) / (end - begin) * 60000,
        "unavoidablePerMin": unavoidable / (end - begin) * 60000,
        "secondsFrozen": sum(g for g in gaps if g > 200) / 1000,
        "gapP99": percentile(sorted(gaps), .99),
        "notDrawnPct": 100 * sum(ts not in drawn for ts in made) / max(1, len(made)),
        "withheld": sum(f["event"] == "withheld" and begin <= f["ts"] / 1000 < end for f in source),
        "restarts": sum(f["event"] == "start" and begin <= f["at"] / 1000 < end for f in source),
        "freshAfterPause": statistics.median(r["fresh"] for r in long) if long else math.nan,
        "touchP50": percentile(sorted(there), .5), "touchP95": percentile(sorted(there), .95),
        "touchToPictureP50": percentile(sorted(back), .5), "touchToPictureP95": percentile(sorted(back), .95),
        "serverCpuMs": cpu / link["seconds"] * 1000,
        "pageCpuMs": page_cpu.get("renderer", 0) + page_cpu.get("GPU", 0),
        "downMB": link["downBytes"] / 1e6, "upPackets": link["upPackets"],
        "recover": recover, "folder": str(folder),
    }


ROWS = [
    ("pictures drawn per second", "drawnFps", 1), ("age of a drawn picture, p50 ms", "ageP50", 1), ("  p95", "ageP95", 1), ("  p99", "ageP99", 1),
    ("age of what is on screen, p50 ms", "staleP50", 1), ("  p95", "staleP95", 1), ("  p99", "staleP99", 1),
    ("  p99 if only the radio cost time", "idealP99", 1), ("  p99 beyond the radio (M1)", "excessP99", 1),
    ("freezes over 200 ms, per minute", "freezesPerMin", 1), ("  pauses of the radio over 200 ms", "unavoidablePerMin", 1), ("seconds frozen", "secondsFrozen", 2),
    ("made but not drawn, %", "notDrawnPct", 2), ("not made, window full", "withheld", 0), ("video restarts", "restarts", 1),
    ("fresh picture after a pause, ms", "freshAfterPause", 0),
    ("touch to Android Auto, p50 ms", "touchP50", 1), ("  p95", "touchP95", 1),
    ("touch to new picture, p50 ms", "touchToPictureP50", 1), ("  p95", "touchToPictureP95", 1),
    ("server CPU, ms per s", "serverCpuMs", 0), ("page CPU, ms per s", "pageCpuMs", 0), ("sent, MB", "downMB", 1), ("packets from the car", "upPackets", 0),
]


def show(columns):
    """[columns] is {title: [results]}; each cell is the median of its runs, with the range if there are several."""
    def cell(results, key, digits):
        values = [r[key] for r in results if not math.isnan(r[key])]
        if not values:
            return "-"
        middle = f"{statistics.median(values):.{digits}f}"
        return middle if len(values) == 1 else f"{middle} ({min(values):.{digits}f}-{max(values):.{digits}f})"
    phone.table([[text, *[cell(results, key, digits) for results in columns.values()]] for text, key, digits in ROWS], ["", *columns])


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["run", "compare", "outage", "build"])
    parser.add_argument("targets", nargs="+")
    parser.add_argument("--radio", nargs="+", default=["hold", "lossy"], choices=["clean", "hold", "lossy"])
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--seeds", type=int, nargs="+", default=[1, 2, 3])
    parser.add_argument("--seconds", type=float, default=60)
    parser.add_argument("--outage", nargs="+", default=[])
    parser.add_argument("--window", choices=["skip", "queue", "deaf"], default="skip")
    parser.add_argument("--no-flow", action="store_true")
    parser.add_argument("--max-fps", type=int)
    parser.add_argument("--headed", action="store_true")
    parser.add_argument("--port-base", type=int, default=18500)
    args = parser.parse_args()
    # Two runs at once would share the ports, and each would measure the other's load.
    lock = open(Path(tempfile.gettempdir()) / "tesmaps-e2e.lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("another run uses the rig, waiting for it", flush=True)
        fcntl.flock(lock, fcntl.LOCK_EX)
    load = os.getloadavg()[0]
    if load > 8:
        print(f"! load is {load:.1f}: this Mac is busy, so delays may be the Mac's own")
    built = [build(t) for t in args.targets]
    if args.command == "build":
        return
    if args.command == "run":
        name, tree, flags = built[0]
        result = run(name, tree, flags, args, args.radio[0], args.seed, args.outage)
        show({f"{name} {args.radio[0]} {args.seed}": [result]})
        for r in result["recover"]:
            print(f"radio away {r['away']} ms: fresh picture after {r['fresh']} ms, steady after {r['steady']} ms")
        print(result["folder"])
    elif args.command == "compare":
        for radio in args.radio:
            columns = {name: [] for name, *_ in built}
            for i, seed in enumerate(args.seeds):
                for name, tree, flags in built if i % 2 == 0 else built[::-1]:  # AB BA AB, so that a slow minute hits both.
                    columns[name].append(run(name, tree, flags, args, radio, seed))
                    print(".", end="", flush=True)
            print(f"\n\nradio '{radio}', seeds {args.seeds}, {args.seconds:g} s each, window '{args.window}'\n")
            show(columns)
    else:
        rows = []
        for name, tree, flags in built:
            result = run(name, tree, flags, args, "clean", 1, ["10:1", "25:5", "45:15"], seconds=80)
            rows += [[name, r["away"], r["fresh"], r["steady"]] for r in result["recover"]]
            rows.append([f"{name}: {result['restarts']} restarts, {result['notDrawnPct']:.1f}% not drawn", "", "", ""])
        phone.table(rows, ["", "link gone, ms", "fresh picture after, ms", "steady after, ms"])


if __name__ == "__main__":
    import signal
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    main()
