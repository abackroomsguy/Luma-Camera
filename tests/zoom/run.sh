#!/usr/bin/env bash
# Install and test the signed release with genuine multi-pointer events on a specified phone.
set -euo pipefail
serial=${1:?Usage: tests/zoom/run.sh SERIAL}
case "$serial" in
    59101FDCR000CT) lock=/tmp/luma-pixel-adb.lock; pixel=true ;;
    RZCX90L84PH) lock=/tmp/a55-adb.lock; pixel=false ;;
    *) echo "No exclusive test lock configured for this serial" >&2; exit 2 ;;
esac
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
javac --release 8 -cp "$sdk" -d classes "$root/tests/zoom/ZoomTest.java"
jar cf test.jar -C classes .
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output . test.jar
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/zoom/AndroidManifest.xml" -o base.apk
zip -q -0 base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$root/.private/device-build.jks" --ks-pass pass:android --out test.apk aligned.apk
exec 9>"$lock"
flock -x 9
device() { adb -s "$serial" "$@"; }
device install -r "$root/builds/a55-lens.apk"
device shell pm grant dev.a55.lens android.permission.CAMERA
device install -r test.apk
if device shell dumpsys window policy | rg -q 'showing=true'; then
    echo 'Unlock the phone for touch injection' >&2
    exit 1
fi
# Use only our package for timing, input and graphics counters.
device shell am start -S -W -n dev.a55.lens/.CameraActivity
device shell input keyevent KEYCODE_HOME
sleep 0.4
device shell am start -W -n dev.a55.lens/.CameraActivity
device shell dumpsys gfxinfo dev.a55.lens reset > /dev/null
device shell am instrument -w -e pixel "$pixel" dev.luma.zoomtest/.ZoomTest | tee gesture.log
device shell dumpsys gfxinfo dev.a55.lens | rg 'Total frames rendered|Janky frames:|percentile:' || true
device shell dumpsys meminfo dev.a55.lens | rg 'TOTAL PSS:|TOTAL RSS:' || true
rg -q 'PASS hold' gesture.log
