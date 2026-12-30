#!/bin/bash
# Copies the app's session logs from the phone to ~/Downloads/tesmaps-logs-<today>/telemetry and prints the table.
# Reads only. The logs stay out of git: they tell when somebody drove.
set -euo pipefail
target="$HOME/Downloads/tesmaps-logs-$(date +%Y-%m-%d)"
mkdir -p "$target"
adb -d pull /sdcard/Android/data/com.tesmaps.app/files/telemetry "$target/" | tail -1
python3 "$(dirname "$0")/drive-report.py" --base "$target/telemetry"
