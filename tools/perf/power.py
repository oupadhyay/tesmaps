#!/usr/bin/env python3
"""How much power the phone takes, by rail, and who uses the processor.

  power.py record <label> [--seconds 60]     records on the phone, then prints the table
  power.py show <trace> [--from 10 --to 40]  prints the table of a trace again, or of a part of it (seconds)
  power.py compare <a.json> <b.json> ...     tables side by side; the last column is the change from first to last

The rails are the phone's own energy counters, behind the battery and the charger. Charging over USB therefore does not
distort them (it does warm the phone, and it makes the battery current useless). Their sum is not the whole phone.
"""
import argparse
import csv
import hashlib
import io
import json
import os
import subprocess
import time
import urllib.request
from pathlib import Path

import phone

TRACE_PROCESSOR = ("https://commondatastorage.googleapis.com/perfetto-luci-artifacts/v60.0/mac-arm64/trace_processor_shell",
                   "754ec17064748926fc4648b381e7f1987875d81d8a776366e4c0d85b170ae894")
ON_PHONE = "/data/misc/perfetto-traces/tesmaps-power.pftrace"

# Perfetto's rail names on the Pixel 9 Pro XL. Which rail feeds the video encoder is not documented: 'multimedia' is
# named VDD_CAM in the hardware, and the encoder may sit on 'system.fabric' instead.
GROUPS = {
    "CPU big": ["cpu.big"],
    "CPU mid": ["cpu.mid", "cpu.mid.mem"],
    "CPU little": ["cpu.little"],
    "GPU": ["gpu"],
    "Multimedia": ["multimedia"],
    "System fabric": ["system.fabric"],
    "DRAM": ["ddr.a", "ddr.b", "ddr.c", "memory.interface"],
    "Modem": ["modem", "radio.frontend", "mmwave"],
    "Wi-Fi and BT": ["wifi.bt"],
    "Display": ["display"],
    "Camera": ["camera"],
    "TPU": ["tpu"],
    "Audio and sensors": ["aoc.logic", "aoc.memory"],
    "Storage": ["ufs"],
}
# Small regulators that hang behind these: they would be counted twice in the sum.
INSIDE_OTHERS = {"ddr.b", "ufs", "udfps"}
PROCESSES = {
    "tesmaps": [phone.APP],
    "Android Auto": [phone.GEARHEAD],
    "Maps": ["com.google.android.apps.maps"],
    "SurfaceFlinger": ["surfaceflinger"],
    "Video codec": ["media.hwcodec", "samsung.hardware.media.c2", "google.hardware.media.c2", "mediacodec", "media.swcodec"],
    "Wi-Fi": ["android.hardware.wifi", "wpa_supplicant", "hostapd", "wificond"],
    "system_server": ["system_server"],
}


def trace_processor():
    path = phone.out_dir("bin") / "trace_processor_shell"
    if not path.exists():
        url, want = TRACE_PROCESSOR
        data = urllib.request.urlopen(url).read()
        if hashlib.sha256(data).hexdigest() != want:
            raise SystemExit("trace_processor_shell does not match its checksum")
        path.write_bytes(data)
        path.chmod(0o755)
    return str(path)


def query(trace, sql):
    file = phone.out_dir("tmp") / f"query-{os.getpid()}.sql"
    file.write_text(sql)
    try:
        done = subprocess.run([trace_processor(), "-q", str(file), str(trace)], capture_output=True, text=True)
    finally:
        file.unlink()
    if done.returncode:
        raise SystemExit(done.stderr[-2000:])
    return list(csv.DictReader(io.StringIO(done.stdout)))


def rail_milliwatts(samples, start, end):
    """Mean power of each rail. [samples] are (rail, ns, microwatt-seconds so far); the window is cut to its samples."""
    first, last = {}, {}
    for rail, ts, energy in samples:
        if start <= ts <= end:
            first.setdefault(rail, (ts, energy))
            last[rail] = (ts, energy)
    # uWs / ns = 1e-6 J / 1e-9 s = 1000 W = 1e6 mW
    return {rail: (last[rail][1] - energy) / (last[rail][0] - ts) * 1e6 for rail, (ts, energy) in first.items() if last[rail][0] > ts}


def grouped(rails):
    used = {name for names in GROUPS.values() for name in names}
    rows = {group: sum(rails[n] for n in names if n in rails) for group, names in GROUPS.items() if any(n in rails for n in names)}
    rows["Other regulators"] = sum(mw for name, mw in rails.items() if name not in used and name not in INSIDE_OTHERS)
    rows["SUM of the rails"] = sum(mw for name, mw in rails.items() if name not in INSIDE_OTHERS)
    return rows


def process_group(name):
    name = name or ""
    return next((label for label, parts in PROCESSES.items() if any(p in name for p in parts)), None)


def analyse(trace, start_s=None, end_s=None):
    bounds = query(trace, "select min(ts) a, max(ts) b from counter c join track t on c.track_id=t.id where t.name like 'power.rails.%';")[0]
    if bounds["a"] in ("", "[NULL]"):
        first, last = (int(v) for v in query(trace, "select start_ts a, end_ts b from trace_bounds;")[0].values())
    else:
        first, last = int(bounds["a"]), int(bounds["b"])
    start = first + int((start_s or 0) * 1e9)
    end = min(last, first + int(end_s * 1e9)) if end_s else last
    seconds = (end - start) / 1e9
    samples = [(r["name"].removeprefix("power.rails."), int(r["ts"]), float(r["value"])) for r in query(
        trace, "select t.name, c.ts, c.value from counter c join track t on c.track_id=t.id where t.name like 'power.rails.%' order by c.ts;")]
    rails = rail_milliwatts(samples, start, end)
    # Cores are numbered little to big; their highest speed tells the clusters apart. Cycles compare work better than
    # time: a slow core needs more ms for the same work.
    threads = query(trace, f"""
        INCLUDE PERFETTO MODULE linux.cpu.frequency;
        create perfetto table sched_part as select ts, dur, cpu, utid from sched join thread using (utid)
          where dur > 0 and not is_idle and ts >= {start} and ts < {end};
        create perfetto table freq_part as select ts, dur, cpu, freq from cpu_frequency_counters where dur > 0;
        create virtual table busy using span_left_join(sched_part partitioned cpu, freq_part partitioned cpu);
        select p.name process, t.name thread, sum(b.dur) dur, sum(b.dur * coalesce(b.freq, 0) / 1e6) kcycles
          from busy b join thread t using (utid) left join process p using (upid) group by b.utid;""")
    result = {"trace": str(trace), "seconds": round(seconds, 2), "rails": {k: round(v, 1) for k, v in sorted(rails.items())},
              "groups": {k: round(v, 1) for k, v in grouped(rails).items()} if rails else {}, "processes": {}, "threads": {}}
    total = 0.0
    for row in threads:
        ms, mcycles = float(row["dur"]) / 1e6 / seconds, float(row["kcycles"]) / 1e3 / seconds
        total += ms
        group = process_group(row["process"] if row["process"] != "[NULL]" else row["thread"])
        if not group:
            continue
        entry = result["processes"].setdefault(group, {"ms": 0.0, "mcycles": 0.0})
        entry["ms"] += ms
        entry["mcycles"] += mcycles
        if group in ("tesmaps", "Android Auto"):
            thread = result["threads"].setdefault(f"{group}: {row['thread']}", {"ms": 0.0, "mcycles": 0.0})
            thread["ms"] += ms
            thread["mcycles"] += mcycles
    result["cpuMsPerSecond"] = round(total, 1)
    for part in ("processes", "threads"):
        result[part] = {k: {m: round(x, 2) for m, x in v.items()} for k, v in sorted(result[part].items(), key=lambda kv: -kv[1]["ms"])}
    return result


def show(result):
    print(f"\n{result.get('label', Path(result['trace']).name)}: {result['seconds']} s")
    if result["groups"]:
        phone.table([[k, f"{v:.0f}"] for k, v in result["groups"].items()], ["rail group", "mW"])
    print()
    rows = [[k, f"{v['ms']:.1f}", f"{v['mcycles']:.1f}"] for k, v in result["processes"].items()]
    rows.append(["all processes", f"{result['cpuMsPerSecond']:.1f}", ""])
    phone.table(rows, ["process", "CPU ms/s", "Mcycles/s"])
    if result["threads"]:
        print()
        phone.table([[k, f"{v['ms']:.1f}", f"{v['mcycles']:.1f}"] for k, v in list(result["threads"].items())[:14]],
                    ["thread", "CPU ms/s", "Mcycles/s"])
    if "before" in result:
        a, b = result["before"], result["after"]
        print(f"\nthermal status {a['status']} -> {b['status']}, skin {a['skin']} -> {b['skin']} C")


def record(label, seconds):
    """Returns the numbers. The trace and a .json with them stay in .perf/power."""
    phone.require_phone()
    config = (Path(__file__).parent / "power.pbtxt").read_text() + f"\nduration_ms: {int(seconds * 1000)}\n"
    before = phone.thermal()
    # Read-only for the app: Perfetto runs next to it and costs about 1% of one core.
    phone.adb("shell", f"perfetto --txt -c - -o {ON_PHONE}", input=config, timeout=seconds + 60)
    after = phone.thermal()
    path = phone.out_dir("power") / f"{time.strftime('%Y%m%d-%H%M%S')}-{label}.pftrace"
    phone.adb("pull", ON_PHONE, str(path))
    phone.shell(f"rm {ON_PHONE}")
    result = analyse(path) | {"label": label, "before": before, "after": after}
    path.with_suffix(".json").write_text(json.dumps(result, indent=1))
    return result


def compare(files):
    results = [json.loads(Path(f).read_text()) for f in files]
    names = [r.get("label", Path(f).stem) for r, f in zip(results, files)]

    def rows(values, digits):
        keys = list(dict.fromkeys(k for v in values for k in v))
        for key in keys:
            cells = [v.get(key) for v in values]
            first, last = cells[0], cells[-1]
            change = f"{(last - first) / first * 100:+.0f}%" if first and last is not None else ""
            yield [key, *["-" if c is None else f"{c:.{digits}f}" for c in cells], change]

    phone.table(list(rows([r["groups"] for r in results], 0)), ["mW", *names, "change"])
    print()
    for unit in ("ms", "mcycles"):
        phone.table(list(rows([{k: v[unit] for k, v in r["processes"].items()} for r in results], 1)),
                    ["CPU ms/s" if unit == "ms" else "Mcycles/s", *names, "change"])
        print()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    one = commands.add_parser("record")
    one.add_argument("label")
    one.add_argument("--seconds", type=float, default=60)
    one = commands.add_parser("show")
    one.add_argument("trace")
    one.add_argument("--from", dest="start", type=float)
    one.add_argument("--to", dest="end", type=float)
    one = commands.add_parser("compare")
    one.add_argument("files", nargs="+")
    args = parser.parse_args()
    if args.command == "record":
        show(record(args.label, args.seconds))
    elif args.command == "show":
        show(analyse(args.trace, args.start, args.end))
    else:
        compare(args.files)
