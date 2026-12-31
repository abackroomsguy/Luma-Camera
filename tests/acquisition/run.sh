#!/usr/bin/env bash
# The probe captures only into its own package cache and deletes successful case outputs.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
key=${LUMA_TEST_KEY:-"$root/.private/device-build.jks"}
out=${1:-"$(mktemp -d)"}
mkdir -p "$out"
out=$(cd "$out" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
src="$root/android/app/src/main/java/dev/a55/lens"
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/acquisition/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{FlashSafety,CameraRawDevelopment,RawCaptureBuffer,CameraEngine,ComputationalFrame,ComputationalCapture,LensInventory,LensRenderer,Horizon,StillStore,ZoomPolicy,LocalPreview,VideoCapture}.kt "$root/shared/m43/src" "$root/tests/acquisition/AcquisitionProbe.kt" -d camera.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output . camera.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out test.apk aligned.apk
serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
exec 9>/tmp/a55-adb.lock
flock -x 9
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
device install -r -g test.apk
device shell am start -S -W -n dev.luma.acquisition/.AcquisitionProbe
pid=$(device shell pidof dev.luma.acquisition | tr -d '\r')
for attempt in $(seq 1 50); do
    device exec-out run-as dev.luma.acquisition cat files/acquisition.log > "$out/acquisition.log" || true
    if rg -q 'PASS acquisition|FATAL EXCEPTION|FAIL [0-9]' "$out/acquisition.log"; then break; fi
    sleep 1
done
cat "$out/acquisition.log"
rg -q 'PASS acquisition' "$out/acquisition.log"
device exec-out run-as dev.luma.acquisition cat files/summary.txt > "$out/capabilities.txt"
