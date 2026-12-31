#!/usr/bin/env bash
# Build the app once with scripts/build-android.sh to populate A55_TOOLS and the local signing key.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
key="$root/.private/device-build.jks"
sdk="$cache/android-35/android.jar"
bt="$cache/android-15"
[[ -f $sdk && -f $key && -f $cache/r8.jar ]] || { echo "Build the Android app first."; exit 1; }
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
src="$root/android/app/src/main/java/dev/a55/lens"
cd "$work"
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/camera2/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{FlashSafety,CameraRawDevelopment,RawCaptureBuffer,CameraEngine,LensInventory,LensRenderer,Horizon,StillStore,ComputationalFrame,ComputationalCapture,ZoomPolicy,LocalPreview,VideoCapture}.kt \
    "$root/shared/m43/src" "$root/tests/camera2/Probe.kt" -d probe.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output dex.zip \
    probe.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
unzip -o dex.zip classes.dex
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out probe.apk aligned.apk
# Keep install, launches, and measurements exclusive across projects.
serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
exec 9>/tmp/a55-adb.lock
flock -x 9
[[ $(adb -s "$serial" shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
adb -s "$serial" install -r -g probe.apk
if [[ ${1:-} == --benchmark ]]; then
    adb -s "$serial" shell am start -S -W -n dev.a55.probe/.Probe --ez benchmark true --ez fixed "${2:-false}"
    pid=$(adb -s "$serial" shell pidof dev.a55.probe | tr -d '\r')
    for pass in $(seq 1 36); do
        adb -s "$serial" exec-out run-as dev.a55.probe cat files/preview-benchmark.txt > device.log || true
        if grep -q 'BENCH_DONE' device.log; then
            cat device.log
            echo "Benchmark log saved in $work/device.log"
            exit 0
        fi
        sleep 2
    done
    cat device.log
    exit 1
fi
adb -s "$serial" shell am start -S -W -n dev.a55.probe/.Probe
pid=$(adb -s "$serial" shell pidof dev.a55.probe | tr -d '\r')
timeout 120 adb -s "$serial" logcat -d --pid="$pid" -s A55Camera:I A55Probe:I > device.log
for pass in $(seq 1 36); do
    if grep -q 'VIDEO_PASS' device.log; then break; fi
    sleep 2
    adb -s "$serial" logcat -d --pid="$pid" -s A55Camera:I A55Probe:I > device.log
done
cat device.log
adb -s "$serial" shell run-as dev.a55.probe cat files/camera2-diagnostics.txt > diagnostics.txt
echo "Camera2 log and diagnostics saved in $work"
python3 - <<'PY'
import re
from pathlib import Path
lines = Path("device.log").read_text()
captures = re.findall(r"A55Probe: result zoom=([\d.]+) id=(\d+) crop=[\d.]+ originals=(\d+)", lines)
# Runtime policy anchors 1.0x on the main rear camera (ID 0 on the authorized
# A55); below 1x it selects the ultrawide (ID 2). This checks the generated
# probe's observed behavior against that topology, not hardcoded app logic.
expected = [("0.6","2","1"), ("1.0","0","1"), ("1.99","0","3"), ("2.0","0","1"), ("10.0","0","1"), ("100.0","0","1"), ("1.99","0","1"), ("0.6","2","1")]
assert captures == expected, (captures, expected)
resume = re.search(r"RESUME fps=([\d.]+)", lines)
assert resume and float(resume[1]) > 0, "No rendered frames after camera restart"
assert "VIDEO_PASS size=1280x720" in lines, "Video recording did not pass"
print("Authorized A55 routing, stills, restart and video passed.")
PY
