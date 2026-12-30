#!/bin/bash
# Everything on the phone in one go. Says so when a person is needed, goes on after an error, leaves one summary.
#
#   bash tools/perf/all.sh                  measures the build that is on the phone
#   bash tools/perf/all.sh <signed.apk>     then installs this one, and measures it too. Giving the file is the go-ahead
#
# A person: plug the phone in, start Android Auto's head unit server, later tap 'Start streaming' in tesmaps (once for
# each build). About 45 min before the install and 85 after it. Results: .perf/all/<time>/summary.md, written as it goes.
set -uo pipefail
cd "$(dirname "$0")/../.."
# A Mac that falls asleep would end the run.
[ -n "${AWAKE:-}" ] || exec env AWAKE=1 caffeinate -i bash "$PWD/tools/perf/all.sh" "$@"
P=tools/perf
apk="${1:-}"
[ -z "$apk" ] || apk="$(cd "$(dirname "$apk")" && pwd)/$(basename "$apk")"
[ -z "$apk" ] || [ -f "$apk" ] || { echo "ERROR: no $apk" >&2; exit 1; }
bench="${NATIVE_BENCH:-$PWD/../px-native/native/out/bench}"

mkdir -p .perf && echo '*' > .perf/.gitignore
out="$PWD/.perf/all/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
summary="$out/summary.md"
echo "# Phone run, $(date '+%Y-%m-%d %H:%M')" > "$summary"
steps=0

note() { echo "$*"; printf '\n%s\n' "$*" >> "$summary"; }

# step <title> <command...>: runs it, shows it, and adds its output to the summary. Its error does not end the run.
step() {
  local title="$1" begin=$SECONDS log result code
  shift
  steps=$((steps + 1))
  log="$out/$(printf %02d $steps).log"
  printf '\n===== %s. %s\n' "$steps" "$title"
  "$@" 2>&1 | tee "$log"
  code=${PIPESTATUS[0]}
  [ "$code" = 0 ] && result=ok || result="FAILED ($code)"
  { printf '\n## %s. %s: %s, %s min\n\n```\n' "$steps" "$title" "$result" "$(((SECONDS - begin + 30) / 60))"
    # The tables are at the end; the log has everything.
    tail -60 "$log"
    printf '```\n'; } >> "$summary"
  return "$code"
}

# need <what> [title]: waits for a person. Without one, the steps that need it are left out.
need() { python3 $P/phone.py wait "$1" || { note "**Left out: nobody was there for '$1'.**"; return 1; }; }

backup() {
  local file=".perf/apk/installed-$(date +%Y%m%d-%H%M%S).apk"
  mkdir -p .perf/apk
  adb -d pull "$(adb -d shell pm path com.tesmaps.app | tr -d '\r' | sed -n 's/^package://p' | head -1)" "$file" | tail -1
  echo "The way back: bash tools/install-apk.sh \"$PWD/$file\""
}

ackdelay() {
  sh android/core-aap/quickack/build.sh && adb -d push android/core-aap/build/ackdelay /data/local/tmp/ >/dev/null || return
  adb -d shell 'chmod 755 /data/local/tmp/ackdelay && /data/local/tmp/ackdelay 300; rm /data/local/tmp/ackdelay'
}

server_is_free() {
  # After an unclean end the server takes nobody, although it still runs.
  if grep -qE "No answer|NO ANSWER|could not say goodbye" "$out/$(printf %02d $steps).log"; then need new-server; else need server; fi
}

stream() { need streaming && need link; }

install() {
  local signer
  signer="$(/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0/apksigner verify --print-certs "$apk" 2>/dev/null | sed -n 's/.*SHA-256 digest: //p' | head -1)"
  [[ "$signer" == 4b4a3c7e* ]] || { echo "$apk does not have the phone's key, so Android would refuse it"; return 1; }
  # A minute after Chrome left, tesmaps says goodbye to Android Auto. Before that, an install would make its server deaf.
  if adb -d shell dumpsys activity services com.tesmaps.app | grep -q SmokeTestForegroundService; then sleep 90; fi
  bash tools/install-apk.sh "$apk"
}

need phone || exit 1
echo ">>> You can do this now, it saves time later: Android Auto settings > three dots > Start head unit server."
echo ">>> Leave tesmaps stopped until this script asks for it."

step "What is on the phone" python3 $P/phone.py
step "Backup of the installed app" backup
step "Logs of the drives" bash $P/phone-logs.sh
step "Loopback TCP of this phone, with and without quick ACKs (no Android Auto)" ackdelay
if [ -x "$bench/bench-base" ]; then
  step "Rust server on the phone, old and new (no app)" bash $P/native-bench.sh "$bench/bench-base" "$bench/bench-new" 5 --radio clean --seconds 20
else note "**Left out: no benches in $bench.**"; fi

if need stopped; then
  step "Power, tesmaps not running" python3 $P/ab.py run idle
  if need server; then
    step "Android Auto without ACKs: skip, queue or hang up?" python3 $P/aa-window.py hold
    server_is_free && step "Android Auto with late ACKs" python3 $P/aa-window.py late
    server_is_free && step "Android Auto, normal ACKs: do large frames come late?" python3 $P/aa-window.py steady --seconds 60
    server_is_free && step "Android Auto paced by ACKs, with power" python3 $P/aa-window.py pace --power
    server_is_free && step "Protocol 6.1: keyframes, and does it still wait for ACKs?" python3 $P/aa-window.py hold --seconds 1 3 --version 6.1
    server_is_free
  fi
fi

if stream; then
  step "Installed build: waiting, moving and still map" python3 $P/ab.py run wait move still still move
fi

version="$(adb -d shell dumpsys package com.tesmaps.app | sed -n 's/.*versionName=//p' | head -1 | tr -d '\r')"
if [ -n "$apk" ]; then
  step "Install" install && version="0.5"
fi

case "$version" in
  0.[0-4].*) note "The phone has $version, which has no switches: the steps after the install are left out." ;;
  *)
    if stream; then
      step "Quick ACKs off and on, 1080p, moving map" python3 $P/ab.py run quickack-off quickack-on quickack-on quickack-off
      [ -n "$apk" ] && stream && step "New build: moving and still map (compare with before)" python3 $P/ab.py run move still still move
      stream && step "Flow control off and on" python3 $P/ab.py run flow-off flow-on flow-on flow-off
      stream && step "Link gone for 1, 5 and 15 s" python3 $P/ab.py outage flow-off flow-on
      stream && step "60 and 30 frames per second" python3 $P/ab.py run fps60 fps30 fps30 fps60
      stream && step "Performance hint" python3 $P/ab.py run hint-off hint-on hint-efficient hint-efficient hint-on hint-off
      step "All switches back to their defaults" python3 $P/ab.py reset
    fi ;;
esac
step "The phone after all this" python3 $P/phone.py

printf '\n===== Done\n'
grep '^## ' "$summary" | sed 's/^## /  /'
echo "$summary"
