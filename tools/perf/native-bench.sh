#!/bin/bash
# CPU per frame of the Rust server on the phone itself, old against new, in turns (ABBA...). Touches no app.
#
#   bash tools/perf/native-bench.sh <old bench for arm64> <new bench for arm64> [rounds] [bench options...]
#   e.g. ... old new 5 --radio clean --seconds 30 --flow
#
# All threads stay on the three middle cores (4 to 6 on the Pixel 9), because the same work costs several times as much
# time on a small core as on a big one. Even so, compare ranges: on a Mac, one binary against itself differed by 62%.
# Build one with: cd native/tesmaps-wt && ANDROID_NDK_HOME=... cargo ndk -t arm64-v8a build --release -p tesmaps-wt-bench
set -euo pipefail
old="$1" new="$2" rounds="${3:-5}"
shift 3 2>/dev/null || shift $#
[ $# -gt 0 ] || set -- --radio clean --seconds 30
place=/data/local/tmp/tesmaps-bench
adb -d get-state >/dev/null
adb -d shell mkdir -p $place
adb -d push "$old" $place/old >/dev/null
adb -d push "$new" $place/new >/dev/null
adb -d shell chmod 755 $place/old $place/new
pin="taskset 70"
adb -d shell "$pin true" </dev/null >/dev/null 2>&1 || { pin=""; echo "! cannot choose the cores on this phone: expect noise"; }
out="$(cd "$(dirname "$0")/../.." && pwd)/.perf/native"
mkdir -p "$out"
file="$out/$(date +%Y%m%d-%H%M%S).jsonl"
# UDP send calls of the whole phone so far. One call that Android splits into many packets (GSO) counts once.
sends() { adb -d shell "awk '/^Udp:/ && \$2 ~ /[0-9]/ { print \$5 }' /proc/net/snmp" </dev/null 2>/dev/null | tr -dc '0-9' | sed 's/^$/0/' | grep . || echo 0; }
for round in $(seq "$rounds"); do
  [ $((round % 2)) = 1 ] && order="old new" || order="new old"
  for which in $order; do
    sends="$(sends)"
    line="$(adb -d shell "cd $place && $pin ./$which run $* --seed $round" </dev/null | tail -1)"
    echo "{\"which\":\"$which\",\"round\":$round,\"sends\":$(($(sends) - sends)),\"r\":$line}" >> "$file"
    printf .
  done
done
echo
adb -d shell rm -r $place
python3 - "$file" <<'PY'
import json, statistics, sys
runs = [json.loads(line) for line in open(sys.argv[1])]
for run in runs:
    # Relay and client run on the phone too and send each packet by itself, so take theirs off.
    r = run["r"]
    if run["sends"] and r.get("made"):
        r["sendsPerFrame"] = (run["sends"] - r["downPackets"] - 2 * r["upPackets"]) / r["made"]
print(f"{'':16}{'old':>22}{'new':>22}  change")
for key in ("cpuUsPerFrame", "sendsPerFrame", "ageP50", "ageP99", "staleP99", "restarts", "upPackets"):
    cells = []
    for which in ("old", "new"):
        cells.append([r["r"][key] for r in runs if r["which"] == which and r["r"].get(key) is not None])
    if all(cells):
        a, b = map(statistics.median, cells)
        print(f"{key:16}" + "".join(f"{f'{statistics.median(c):.1f} ({min(c):.1f}-{max(c):.1f})':>22}" for c in cells) + (f"  {(b - a) / a * 100:+.0f}%" if a else ""))
PY
echo "saved $file"
