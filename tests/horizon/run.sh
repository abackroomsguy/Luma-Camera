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
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/horizon/AndroidManifest.xml" -A "$root/android/app/src/main/assets" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/exif.jar" "$src"/{LensRenderer,Horizon,ZoomPolicy,LocalPreview,VideoCapture}.kt \
    "$root/shared/m43/src" "$root/tests/horizon/Probe.kt" -d probe.jar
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
    serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
    phone() { adb -s "$serial" "$@"; }
    record() { printf '%s Luma horizon %s %s\n' "$(date -Is)" "$serial" "$*" >> /tmp/android-device.log; }
    [[ "$(phone shell getprop ro.product.model | tr -d '\r')" == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
    phone shell pm path dev.luma.horizonprobe || true
    if phone shell dumpsys window policy | grep 'showing=true' >/dev/null; then echo 'Phone locked'; exit 1; fi
    record "Installing isolated horizon probe $(sha256sum probe.apk)"
    phone install --no-incremental -r probe.apk
    record "Launching synthetic AVC chart test in private cache"
    phone shell am start -S -W -n dev.luma.horizonprobe/.Probe
    for step in $(seq 1 36); do
        sleep .5
        status=$(phone exec-out run-as dev.luma.horizonprobe cat files/status || true)
        [[ "$status" == DONE || "$status" == FAIL* ]] && break
    done
    record "Probe result $status"
    [[ "$status" == DONE ]] || { echo "$status"; exit 1; }
    phone exec-out run-as dev.luma.horizonprobe cat cache/chart.mp4 > chart.mp4
) 9>>/tmp/android-device.lock 8>>/tmp/a55-adb.lock
echo "$work/chart.mp4"
"$root/desktop/.venv/bin/python" "$root/tests/horizon/check.py" chart.mp4
