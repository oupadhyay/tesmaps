#!/bin/sh
# Measures one video frame in core-aap: `bench.sh` for the working tree, `bench.sh <commit>` for that commit with the
# bench of the working tree. Needs JAVA_HOME (JDK 21).
# CONSCRYPT_JAR=<conscrypt-openjdk-uber jar from Maven Central> measures with the TLS library that Android uses.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
if [ $# -gt 0 ]; then
  git -C "$root" archive "$1" | tar x -C "$work"
  cp "$here/src/test/kotlin/com/tesmaps/aap/AapBench.kt" "$work/android/core-aap/src/test/kotlin/com/tesmaps/aap/"
  [ ! -f "$root/local.properties" ] || cp "$root/local.properties" "$work/"
  root=$work
fi
cat > "$work/bench.gradle" <<'G'
allprojects {
  if (path == ":core-aap") afterEvaluate {
    tasks.register("aapBench", JavaExec) {
      classpath = sourceSets.test.runtimeClasspath + files(System.getenv("CONSCRYPT_JAR") ?: [])
      mainClass = "com.tesmaps.aap.AapBench"
      jvmArgs "-Xmx1g", "-XX:+UseSerialGC"
    }
  }
}
G
cd "$root"
./gradlew -q --init-script "$work/bench.gradle" :core-aap:aapBench
