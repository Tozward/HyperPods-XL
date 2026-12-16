#!/bin/sh
# Runs every benchmark in its own JVM and (when a device is attached) its own dalvikvm
# process, so one benchmark's JIT state or heap cannot skew the next.
# Usage: BENCH_OUT=dir scripts/bench.sh [jvm|device|both]
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 21}"
MODE="${1:-both}"
OUT="${BENCH_OUT:-$ROOT/bench/out}"
mkdir -p "$OUT"
./gradlew :bench:deviceJar --offline -q
JAR="$ROOT/bench/build/device/hyperpods-bench.jar"
NAMES="$("$JAVA_HOME/bin/java" -cp "$JAR" bench.BenchMainKt --list)"
prepare_device() {
    : "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
    DEX="$ROOT/bench/build/device/dex"
    rm -rf "$DEX" && mkdir -p "$DEX"
    D8="$(ls -d "$ANDROID_HOME"/build-tools/*/d8 | sort -V | tail -1)"
    "$D8" --min-api 36 --output "$DEX" "$JAR"
    adb push "$DEX/classes.dex" /data/local/tmp/hyperpods-bench.dex >/dev/null
}
run_jvm() {
    echo '[' > "$OUT/jvm.json"
    first=1
    for name in $NAMES; do
        line="$("$JAVA_HOME/bin/java" -cp "$JAR" bench.BenchMainKt --json "$name" | sed -n '2p')"
        [ $first -eq 1 ] || printf ',\n' >> "$OUT/jvm.json"
        printf '%s' "$line" >> "$OUT/jvm.json"
        first=0
    done
    echo '' >> "$OUT/jvm.json"; echo ']' >> "$OUT/jvm.json"
}
run_device() {
    echo '[' > "$OUT/device.json"
    first=1
    for name in $NAMES; do
        line="$(adb shell "/apex/com.android.art/bin/dalvikvm -Xcompiler-option --compiler-filter=speed -cp /data/local/tmp/hyperpods-bench.dex bench.BenchMainKt --json $name" | sed -n '2p' | tr -d '\r')"
        [ $first -eq 1 ] || printf ',\n' >> "$OUT/device.json"
        printf '%s' "$line" >> "$OUT/device.json"
        first=0
    done
    echo '' >> "$OUT/device.json"; echo ']' >> "$OUT/device.json"
}
case "$MODE" in
    jvm) run_jvm ;;
    device) prepare_device; run_device ;;
    both) run_jvm; prepare_device; run_device ;;
    *) echo "usage: $0 [jvm|device|both] [--out dir]" >&2; exit 2 ;;
esac
