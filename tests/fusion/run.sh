#!/usr/bin/env bash
# JVM compares generated charts against known images, ART runs the same code on the A55.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$repo/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
sourceDir="$repo/android/app/src/main/java/dev/a55/lens"
"$cache/kotlinc/bin/kotlinc" "$sourceDir"/{ComputationalFrame,BurstAlignment,BurstFusion,SignatureField}.kt \
    "$repo/tests/fusion/FusionBench.kt" -d bench.jar
case ${1:-host} in
    host)
        java -cp "bench.jar:$cache/kotlinc/lib/kotlin-stdlib.jar" dev.a55.lens.FusionBenchKt "${2:-$work/charts}" --timing
        ;;
    device)
        serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
        java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$cache/android-35/android.jar" \
            --output bench-dex.jar bench.jar "$cache/kotlinc/lib/kotlin-stdlib.jar"
        exec 9>/tmp/a55-adb.lock
        flock -x 9
        device() { adb -s "$serial" "$@"; }
        [[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
        device shell getprop ro.product.model
        device shell getprop ro.build.version.sdk
        remote=$(device shell mktemp -d /data/local/tmp/luma-fusion-XXXXXX | tr -d '\r')
        cleanup(){ device shell rm -rf "$remote"; rm -rf -- "$work"; }
        trap cleanup EXIT
        device push bench-dex.jar "$remote/bench.jar" >/dev/null
        device shell chmod 444 "$remote/bench.jar"
        device shell "CLASSPATH=$remote/bench.jar app_process /system/bin dev.a55.lens.FusionBenchKt $remote/charts --timing"
        ;;
    *) echo "Use host or device (with LUMA_TEST_SERIAL set to an authorized SM-A556B)" >&2; exit 2 ;;
esac
