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
    RZCX90L84PH)
        java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$cache/android-35/android.jar" \
            --output bench-dex.jar bench.jar "$cache/kotlinc/lib/kotlin-stdlib.jar"
        exec 9>/tmp/a55-adb.lock
        flock -x 9
        device() { adb -s RZCX90L84PH "$@"; }
        device shell getprop ro.product.model
        device shell getprop ro.build.version.sdk
        remote=$(device shell mktemp -d /data/local/tmp/luma-fusion-XXXXXX | tr -d '\r')
        cleanup(){ device shell rm -rf "$remote"; rm -rf -- "$work"; }
        trap cleanup EXIT
        device push bench-dex.jar "$remote/bench.jar" >/dev/null
        device shell chmod 444 "$remote/bench.jar"
        device shell "CLASSPATH=$remote/bench.jar app_process /system/bin dev.a55.lens.FusionBenchKt $remote/charts --timing"
        ;;
    *) echo "Use host or authorized A55 serial RZCX90L84PH" >&2;exit 2 ;;
esac
