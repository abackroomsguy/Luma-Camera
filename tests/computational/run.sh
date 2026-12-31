#!/usr/bin/env bash
# Exercise the release DEX in a separate package so user settings, pairing and photos remain isolated.
set -euo pipefail
serial=${LUMA_TEST_SERIAL:?Set LUMA_TEST_SERIAL to the authorized SM-A556B serial}
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
src="$root/android/app/src/main"
unzip -q "$root/builds/a55-lens.apk" 'classes*.dex' 'assets/*' 'okhttp3/*'
"$bt/aapt2" compile --dir "$src/res" -o resources.zip
"$bt/aapt2" link -I "$sdk" --manifest "$src/AndroidManifest.xml" --rename-manifest-package dev.luma.comptest -A assets resources.zip -o isolated-base.apk
zip -q -0 isolated-base.apk classes*.dex okhttp3/internal/publicsuffix/*
sign() {
    "$bt/zipalign" -f 4 "$1" aligned.apk
    "$bt/apksigner" sign --ks "$root/.private/device-build.jks" --ks-pass pass:android --v4-signing-enabled false --out "$2" aligned.apk
}
sign isolated-base.apk isolated.apk
javac --release 8 -cp "$sdk" -d classes "$root/tests/computational/PhotoTest.java"
jar cf test.jar -C classes .
mkdir testdex
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output testdex test.jar
"$bt/aapt2" link -I "$sdk" --manifest "$root/tests/computational/AndroidManifest.xml" -o test-base.apk
(cd testdex && zip -q -0 ../test-base.apk classes.dex)
sign test-base.apk test.apk
exec 9>/tmp/a55-adb.lock
flock -x 9
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.product.model | tr -d '\r') == SM-A556B ]] || { echo "Only the authorized SM-A556B is supported" >&2; exit 2; }
device install -r isolated.apk
device shell pm grant dev.luma.comptest android.permission.CAMERA
device install -r test.apk
device shell am instrument -w dev.luma.comptestdriver/.PhotoTest | tee output.log
rg -q 'PASS ordinary shutters' output.log
