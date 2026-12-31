#!/usr/bin/env bash
# Test RAW math on a generated calibration target. Does not request phone camera access.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$repo/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
sdk="$cache/android-35/android.jar"
"$cache/kotlinc/bin/kotlinc" -cp "$sdk" "$repo/android/app/src/main/java/dev/a55/lens/CameraRawDevelopment.kt" "$repo/tests/raw-sensor/RawBench.kt" -d bench.jar
case ${1:-host} in
    host) java -cp "bench.jar:$cache/kotlinc/lib/kotlin-stdlib.jar:$sdk" dev.a55.lens.RawBenchKt ;;
    device)
        serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
        java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output test.jar bench.jar "$cache/kotlinc/lib/kotlin-stdlib.jar"
        exec 9>/tmp/a55-adb.lock
        flock -x 9
        device() { adb -s "$serial" "$@"; }
        [[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
        device shell getprop ro.product.model
        device shell getprop ro.build.version.sdk
        temp=$(device shell mktemp -d /data/local/tmp/luma-synthetic-raw-XXXXXX | tr -d '\r')
        cleanup(){ device shell rm -rf "$temp"; rm -rf -- "$work"; }
        trap cleanup EXIT
        device push test.jar "$temp/bench.jar" >/dev/null
        device shell chmod 444 "$temp/bench.jar"
        device shell "CLASSPATH=$temp/bench.jar app_process /system/bin dev.a55.lens.RawBenchKt"
        ;;
    *) echo "Use host or device (with LUMA_TEST_SERIAL set to an authorized SM-A556B)" >&2; exit 2 ;;
esac
