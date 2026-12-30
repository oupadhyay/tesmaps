#!/bin/bash
# Builds the phone app from a worktree: web page, Rust server for arm64, debug APK. Then checks and names the result.
#
#   bash tools/perf/build-apk.sh [worktree]     default: the one that this script is in
#
# The APK is signed with THIS Mac's debug key. The phone's app has the PC's key, so it needs one more step before it can
# go on the phone: docs/perf-10x/install.md. Never uninstall the app to get around that.
set -euo pipefail
here="$(cd "$(dirname "$0")/../.." && pwd)"
tree="$(cd "${1:-$here}" && pwd)"
SDK=/opt/homebrew/share/android-commandlinetools
TOOLS="$SDK/build-tools/35.0.0"
export ANDROID_HOME="$SDK" ANDROID_NDK_HOME="$SDK/ndk/27.2.12479018"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fail() { echo "ERROR: $*" >&2; exit 1; }

commit="$(git -C "$tree" rev-parse --short HEAD)"
[ -z "$(git -C "$tree" status --porcelain)" ] || { commit="$commit-edited"; echo "! $tree has changes that are not committed"; }
[ -d "$tree/web/node_modules" ] || fail "no web/node_modules in $tree"

echo "== web"
(cd "$tree/web" && npm run -s build | tail -1)
echo "== Rust for arm64"
# core-net takes the library from native/out/jniLibs. Android 15 and newer want 16 KB pages, which NDK 27 needs to be told.
(cd "$tree/native/tesmaps-wt" && RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384" \
  cargo ndk -t arm64-v8a -o ../out/jniLibs build --release -j 3 -p tesmaps-wt 2>&1 | tail -1)
library="$tree/native/out/jniLibs/arm64-v8a/libtesmaps_wt.so"
[ -f "$library" ] || fail "no $library"
echo "== APK"
(cd "$tree" && ./gradlew -q --max-workers=2 :app:assembleDebug)
built="$tree/android/app/build/outputs/apk/debug/app-debug.apk"

echo "== checks"
"$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-readelf -lW "$library" | awk '$1 == "LOAD" && $NF != "0x4000" && $NF != "0x10000" { bad = 1 } END { exit bad }' \
  || fail "the library is not linked for 16 KB pages"
"$TOOLS/zipalign" -c -P 16 4 "$built" || fail "the APK is not aligned for 16 KB pages"
listing="$(unzip -l "$built")"
for part in assets/web/index.html lib/arm64-v8a/libtesmaps_wt.so; do grep -q "$part" <<<"$listing" || fail "$part is not in the APK"; done
# The library asks for this method by name when it starts, so an old library or a renamed method shows only on the phone.
# (-c instead of -q: grep -q stops early, and unzip would then count as failed.)
unzip -p "$built" lib/arm64-v8a/libtesmaps_wt.so | grep -ac onVideoDelivered >/dev/null || echo "! the library in the APK does not report delivered frames"
badging="$("$TOOLS/aapt2" dump badging "$built")"
code="$(sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)"
version="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
signer="$("$TOOLS/apksigner" verify --print-certs "$built" | sed -n 's/.*SHA-256 digest: //p' | head -1)"

mkdir -p "$here/.perf/apk" && echo '*' > "$here/.perf/.gitignore"
apk="$here/.perf/apk/tesmaps-$version-$commit.apk"
cp "$built" "$apk"
printf '%-9s %s\n' file "$apk" version "$version (code $code)" commit "$commit" size "$(stat -f %z "$apk") bytes" sha256 "$(shasum -a 256 "$apk" | cut -d' ' -f1)" \
  signer "${signer:0:16}... ($([[ $signer == 4b4a3c7e* ]] && echo 'the key of the phone' || echo 'NOT the key of the phone: see docs/perf-10x/install.md'))"
