#!/bin/sh
# Builds ackdelay for a phone or an arm64 emulator into ../build/ackdelay. To run it:
#   adb -s <serial> push android/core-aap/build/ackdelay /data/local/tmp/ && adb -s <serial> shell /data/local/tmp/ackdelay
set -eu
here=$(cd "$(dirname "$0")" && pwd)
ndk=${ANDROID_NDK_HOME:-/opt/homebrew/share/android-commandlinetools/ndk/27.2.12479018}
mkdir -p "$here/../build"
"$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android30-clang -O2 -Wl,-z,max-page-size=16384 -Wall -Wextra -o "$here/../build/ackdelay" "$here/ackdelay.c"
