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
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/camera2/AndroidManifest.xml" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{CameraEngine,LensInventory,LensRenderer,StillStore,ZoomPolicy}.kt \
    "$root/tests/camera2/Probe.kt" -d probe.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output dex.zip \
    probe.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
unzip -o dex.zip classes.dex
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out probe.apk aligned.apk
adb install -r -g probe.apk
adb shell am start -S -W -n dev.a55.probe/.Probe
pid=$(adb shell pidof dev.a55.probe | tr -d '\r')
timeout 120 adb logcat -d --pid="$pid" -s A55Camera:I A55Probe:I > device.log
for pass in $(seq 1 36); do
    if grep -q 'RESUME fps=' device.log; then break; fi
    sleep 2
    adb logcat -d --pid="$pid" -s A55Camera:I A55Probe:I > device.log
done
cat device.log
adb shell run-as dev.a55.probe cat files/camera2-diagnostics.txt > diagnostics.txt
echo "Camera2 log and diagnostics saved in $work"
python3 - <<'PY'
import re
from pathlib import Path
lines = Path("device.log").read_text()
captures = re.findall(r"A55Probe: result zoom=([\d.]+) id=(\d+) crop=[\d.]+ originals=(\d+)", lines)
expected = [("0.6","2","1"), ("1.0","2","1"), ("4.99","2","3"), ("5.0","0","1"), ("10.0","0","1"), ("100.0","0","1"), ("4.99","2","1"), ("0.6","2","1")]
assert captures == expected, (captures, expected)
resume = re.search(r"RESUME fps=([\d.]+)", lines)
assert resume and float(resume[1]) > 0, "No rendered frames after camera restart"
print("SM-A556B routing, captures and restart passed.")
PY
