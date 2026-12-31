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
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/shutter/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{FlashSafety,CameraRawDevelopment,RawCaptureBuffer,CameraEngine,LensInventory,LensRenderer,Horizon,StillStore,ComputationalFrame,ComputationalCapture,ZoomPolicy,LocalPreview,VideoCapture}.kt \
    "$root/shared/m43/src" "$root/tests/shutter/Probe.kt" "$root/tests/shutter/Recording.kt" -d probe.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output dex.zip \
    probe.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/exif.jar"
unzip -o dex.zip classes.dex
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out probe.apk aligned.apk
# Keep install, launches, and measurements exclusive across projects.
(
    flock -x 9
    flock -x 8
    tail -n 5 /tmp/android-device.log || true
    activity=${1:-Recording}
    [[ "$activity" == Recording || "$activity" == Probe ]]
    serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
    phone() { adb -s "$serial" "$@"; }
    record() { printf '%s Luma shutter %s %s\n' "$(date -Is)" "$serial" "$*" >> /tmp/android-device.log; }
    [[ "$(phone shell getprop ro.product.model | tr -d '\r')" == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
    phone shell pm path dev.luma.shutterprobe || true
    if phone shell dumpsys window policy | grep 'showing=true' >/dev/null; then echo 'Phone locked'; exit 1; fi
    record "Install isolated exposure probe, camera permission, launch $activity on both rear lenses, remove only test clips"
    phone install --no-incremental -r -g probe.apk
    phone shell am start -S -W -n "dev.luma.shutterprobe/.$activity"
    for step in $(seq 1 60); do
        sleep .5
        phone exec-out run-as dev.luma.shutterprobe cat files/status > results
        grep -Eq 'DONE|FAIL' results && break
    done
    cat results
    record "Exposure probe $(tail -n1 results)"
    grep -q DONE results
) 9>>/tmp/android-device.lock 8>>/tmp/a55-adb.lock
