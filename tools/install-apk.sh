#!/bin/bash
# Installs a tesmaps APK that the PC built onto the phone, from a Mac over USB.
#
#   bash install-apk.sh <file.apk>    install (also to go back to an older build)
#   bash install-apk.sh --check       show which build is on the phone
#
# It never uninstalls: that would delete the pairing code and both certificates in the app.
set -euo pipefail
PACKAGE=com.tesmaps.app
cd "$(dirname "$0")"

fail() { echo "ERROR: $*" >&2; exit 1; }

ADB="${ADB:-}"
for candidate in "$(command -v adb || true)" /opt/homebrew/share/android-commandlinetools/platform-tools/adb \
  "$HOME/Library/Android/sdk/platform-tools/adb"; do
  if [ -z "$ADB" ] && [ -x "$candidate" ]; then ADB="$candidate"; fi
done
[ -n "$ADB" ] || fail "adb not found. Run: brew install --cask android-platform-tools"

hash_of() { shasum -a 256 "$1" | cut -d' ' -f1; }
installed_hash() {
  local path
  path="$("$ADB" -d shell pm path $PACKAGE </dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1)"
  [ -n "$path" ] || return 0
  "$ADB" -d shell sha256sum "$path" </dev/null | tr -d '\r' | cut -d' ' -f1
}
name_of() {
  local file
  for file in tesmaps-*.apk; do
    if [ -f "$file" ] && [ "$(hash_of "$file")" = "$1" ]; then echo "$file"; return; fi
  done
  echo "unknown build"
}

state="$("$ADB" -d get-state 2>&1 </dev/null || true)"
case "$state" in
  *device) ;;
  *unauthorized*) fail "Unlock the phone, accept 'Allow USB debugging', then run this again" ;;
  *) fail "No phone over USB ($state). Connect one phone and turn on USB debugging" ;;
esac

before="$(installed_hash)"
echo "On the phone: ${before:-nothing} ($(name_of "${before:-none}"))"
[ "${1:-}" = "--check" ] && exit 0

apk="${1:-}"
[ -f "$apk" ] || fail "Usage: bash install-apk.sh <file.apk>"
want="$(hash_of "$apk")"
if [ "$before" = "$want" ]; then echo "$apk is already installed"; exit 0; fi

# -r keeps the app's data. It works in both directions because every build has the same key and version code.
"$ADB" -d install -r "$apk" </dev/null || fail "Not installed. Do not uninstall the app: that deletes its certificates"
[ "$(installed_hash)" = "$want" ] || fail "The build on the phone does not match $apk"
echo "Installed and verified: $apk"
echo "Open tesmaps and tap Start Smoke Server."
