#!/bin/bash
# Is the APK that came back from the PC the one that was sent, only with the phone's key?
#
#   bash tools/perf/check-signed-apk.sh <sent.apk> <received.apk>
set -euo pipefail
TOOLS=/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0
fail() { echo "ERROR: $*" >&2; exit 1; }
# Name, size and checksum of each file inside, without the old kind of signature.
contents() { unzip -v "$1" | awk 'NF >= 8 && $NF !~ /^META-INF\/.*\.(SF|RSA|MF)$/ { print $NF, $1, $7 }' | sort; }
[ "$(contents "$1" | wc -l)" -gt 10 ] || fail "$1 looks empty"
diff <(contents "$1") <(contents "$2") >/dev/null || fail "the contents differ"
signer="$("$TOOLS/apksigner" verify --print-certs "$2" 2>/dev/null | sed -n 's/.*SHA-256 digest: //p' | head -1)"
[[ "$signer" == 4b4a3c7e* ]] || fail "signed with ${signer:0:8}..., the phone's app has 4b4a3c7e..."
"$TOOLS/zipalign" -c -P 16 4 "$2" || fail "not aligned for 16 KB pages"
echo "Same contents, the phone's key, aligned. sha256 $(shasum -a 256 "$2" | cut -d' ' -f1)"
