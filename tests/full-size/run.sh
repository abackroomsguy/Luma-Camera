#!/usr/bin/env bash
# The probe generates its chart and JPEG in its own cache and requests no device permissions.
set -euo pipefail
serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
key=${A55_SIGNING_KEY:-"$root/.private/device-build.jks"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/full-size/AndroidManifest.xml" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk" "$root/android/app/src/main/java/dev/a55/lens/FullSizeDevelopment.kt" "$root/tests/full-size/FullSizeProbe.kt" -d probe.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output . probe.jar "$cache/kotlinc/lib/kotlin-stdlib.jar"
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --out test.apk aligned.apk
exec 9>/tmp/a55-adb.lock
flock -x 9
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
device install -r test.apk
device shell am start -S -W -n dev.luma.fullsizeprobe/.FullSizeProbe
pid=$(device shell pidof dev.luma.fullsizeprobe | tr -d '\r')
for _ in $(seq 1 50); do
    device logcat -d --pid="$pid" -s LumaFull:I AndroidRuntime:E > probe.log
    if rg -q 'PASS|FAIL|FATAL EXCEPTION' probe.log; then break; fi
    sleep 1
done
cat probe.log
rg -q 'PASS full-size' probe.log
