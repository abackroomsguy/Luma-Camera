#!/usr/bin/env bash
# Only a dedicated EXTRA_OUTPUT URI is granted to the stock Camera capture activity.
set -euo pipefail
serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
root=${LUMA_PROJECT:-$(cd "$(dirname "$0")/../.." && pwd)}
tests=$(cd "$(dirname "$0")" && pwd)
out=${1:?Pass a result JSON path}
out=$(realpath -m "$out")
cache=${A55_TOOLS:-"$root/.tools"}
key=${A55_SIGNING_KEY:-"$root/.private/device-build.jks"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
src="$root/android/app/src/main/java/dev/a55/lens"
"$bt/aapt2" link -I "$sdk" --manifest "$tests/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{CameraEngine,ComputationalFrame,ComputationalCapture,LensInventory,LensRenderer,Horizon,StillStore,ZoomPolicy,LocalPreview,VideoCapture,RawCaptureBuffer,CameraRawDevelopment}.kt "$tests/Comparison.kt" -d camera.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output . camera.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out test.apk aligned.apk
exec 9>/tmp/a55-adb.lock
flock -x 9
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
device install -r -g test.apk
cleanup() {
    device shell am force-stop dev.luma.stockprobe >/dev/null || true
    device shell run-as dev.luma.stockprobe rm -f cache/candidate.jpg cache/reference.jpg >/dev/null || true
    rm -rf -- "$work"
}
trap cleanup EXIT
device shell am start -S -W -n dev.luma.stockprobe/.Comparison
pid=$(device shell pidof dev.luma.stockprobe | tr -d '\r')
for _ in $(seq 1 32); do
    if device logcat -d --pid="$pid" -s LumaCompare:I | rg -q 'launching stock intent'; then break; fi
    sleep .5
done
# Only send inputs while the foreground activity is the expected system camera.
top_stock() { device shell dumpsys activity activities | sed -n '/topResumedActivity=/{p;q;}' | rg -q 'com.sec.android.app.camera/'; }
for _ in $(seq 1 16); do if top_stock; then break; fi;sleep .25;done
if ! top_stock; then echo 'Stock capture activity unavailable'; exit 2; fi
sleep 1
# Access the intent's shutter and confirmation by their labels. Never tap a gallery or thumbnail.
tap_control() {
    python "$tests/control.py" "$serial" "$1"
}
if ! tap_control shutter; then
    if top_stock; then device shell input keyevent KEYCODE_CAMERA; fi
fi
sleep 1
if top_stock; then tap_control confirm || true; fi
for _ in $(seq 1 16); do if device logcat -d --pid="$pid" -s LumaCompare:I | rg -q 'Stock result=-1'; then break; fi; sleep .4; done
if ! device logcat -d --pid="$pid" -s LumaCompare:I | rg -q 'Stock result=-1'; then
    if top_stock; then device shell input keyevent KEYCODE_BACK; fi
    echo 'Stock capture did not return a confirmed photo within the test window'; exit 2
fi
device exec-out run-as dev.luma.stockprobe cat cache/reference.jpg > reference.jpg
device exec-out run-as dev.luma.stockprobe cat cache/candidate.jpg > candidate.jpg
"$root/desktop/.venv/bin/python" "$tests/compare.py" reference.jpg candidate.jpg --out "$out"
cat "$out"
