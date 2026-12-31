#!/usr/bin/env bash
# Build the isolated Android instrumentation probe, install it, and exercise actual MediaStore codecs.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${KOTLIN_HOME:?Set KOTLIN_HOME to the standalone Kotlin compiler directory}"
: "${EXIF_JAR:?Set EXIF_JAR to classes.jar extracted from AndroidX ExifInterface 1.4.1}"
: "${ADB_SERIAL:?Set ADB_SERIAL to the device under test}"
: "${LUMA_ADB_LOCK:?Set LUMA_ADB_LOCK to the exclusive lock for that device}"
platform="$ANDROID_HOME/platforms/android-35/android.jar"
bt="$ANDROID_HOME/build-tools/35.0.0"
lib="$KOTLIN_HOME/lib"
work="$PWD/app/build/editor-probe"
main=app/src/main/java/studio/luma/gallery
probe=app/src/benchmark
mkdir -p "$work/dex"
"$KOTLIN_HOME/bin/kotlinc" "$main/ColorGrade.kt" "$main/PhotoStyle.kt" "$main/EditorRender.kt" "$probe/kotlin/studio/luma/gallery/EditorProbe.kt" \
    -cp "$platform:$EXIF_JAR:$lib/kotlinx-coroutines-core-jvm.jar" -d "$work/probe.jar"
if [[ -n ${R8_JAR:-} ]]; then
    dexer=(java -cp "$R8_JAR" com.android.tools.r8.D8)
else
    dexer=("$bt/d8")
fi
"${dexer[@]}" --min-api 31 --lib "$platform" --output "$work/dex" "$work/probe.jar" \
    "$lib/kotlin-stdlib.jar" "$lib/kotlinx-coroutines-core-jvm.jar" "$EXIF_JAR"
"$bt/aapt2" link -I "$platform" --manifest "$probe/AndroidManifest.xml" -o "$work/base.apk"
(cd "$work/dex" && zip -q -0 "$work/base.apk" classes*.dex)
"$bt/zipalign" -f 4 "$work/base.apk" "$work/aligned.apk"
if [[ ! -f $work/debug.jks ]]; then
    keytool -genkeypair -keystore "$work/debug.jks" -storepass android -keypass android -alias debug \
        -keyalg RSA -validity 3650 -dname CN=LumaEditorTest
fi
"$bt/apksigner" sign --ks "$work/debug.jks" --ks-pass pass:android --out "$work/probe.apk" "$work/aligned.apk"
exec 9>>"$LUMA_ADB_LOCK"
flock -x 9
[[ "$(adb -s "$ADB_SERIAL" shell getprop ro.product.model | tr -d '\r')" == SM-A556B ]] || {
    echo "Only the authorized SM-A556B is supported for device tests." >&2
    exit 2
}
adb -s "$ADB_SERIAL" install -r -t "$work/probe.apk"
adb -s "$ADB_SERIAL" shell am instrument -w studio.luma.gallery.editortest/studio.luma.gallery.EditorProbe | tee "$work/instrumentation.txt"
grep -q 'All editor assertions passed' "$work/instrumentation.txt"
