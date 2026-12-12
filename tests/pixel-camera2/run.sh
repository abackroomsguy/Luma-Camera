#!/usr/bin/env bash
# Build the app once or use the shared SDK/tool cache via A55_TOOLS.
set -euo pipefail
serial=${1:?Pass the serial of the authorized Pixel 10}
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
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/pixel-camera2/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{CameraRawDevelopment,RawCaptureBuffer,CameraEngine,LensInventory,LensRenderer,Horizon,StillStore,ComputationalFrame,ComputationalCapture,ZoomPolicy,LocalPreview,VideoCapture}.kt \
    "$root/tests/pixel-camera2/PixelProbe.kt" -d probe.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output dex.zip \
    probe.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
unzip -o dex.zip classes.dex
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out probe.apk aligned.apk
exec 9>/tmp/luma-pixel-adb.lock
flock -w 120 9
[[ $(adb -s "$serial" shell getprop ro.product.model | tr -d '\r') == "Pixel 10" ]] || { echo "Unexpected device"; exit 1; }
adb -s "$serial" install -r -g probe.apk
adb -s "$serial" shell am start -S -W -n dev.luma.pixelsmoke/.PixelProbe --ez raw ${2:-false}
pid=$(adb -s "$serial" shell pidof dev.luma.pixelsmoke | tr -d '\r')
for pass in $(seq 1 36); do
    adb -s "$serial" logcat -d --pid="$pid" -s A55Camera:I A55Preview:I LumaPixelProbe:I AndroidRuntime:E > device.log
    if grep -Eq 'PASS Pixel route|FATAL EXCEPTION' device.log; then break; fi
    sleep 2
done
cat device.log
adb -s "$serial" shell run-as dev.luma.pixelsmoke cat files/camera2-diagnostics.txt > diagnostics.txt
echo "Camera2 log and diagnostics saved in $work"
grep -q 'PASS Pixel route' device.log
