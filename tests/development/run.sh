#!/usr/bin/env bash
# Uses the real Kotlin queue with an isolated test app, service identity, and generated JPEG.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cache=${A55_TOOLS:-"$root/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
bt="$cache/android-15"
sdk="$cache/android-35/android.jar"
src="$root/android/app/src/main/java/dev/a55/lens"
mkdir -p assets
PYTHONPATH="$root/desktop" "$root/desktop/.venv/bin/python" -c 'from benchmark_raw import write_chart; write_chart("assets/chart.dng",960,720,gain_map=True)'
"$bt/aapt2" link -A assets -I "$sdk" --manifest "$root/tests/development/AndroidManifest.xml" -o base.apk
"$cache/kotlinc/bin/kotlinc" -cp "$sdk:$cache/net/okhttp-4.12.0.jar:$cache/net/okio-jvm-3.6.0.jar" "$src/Desktop.kt" "$root/tests/development/Develop.kt" -d client.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output . client.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/okhttp-4.12.0.jar" "$cache/net/okio-jvm-3.6.0.jar"
unzip -q "$cache/net/okhttp-4.12.0.jar" okhttp3/internal/publicsuffix/{NOTICE,publicsuffixes.gz}
zip -q -0 base.apk classes.dex okhttp3/internal/publicsuffix/*
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$root/.private/device-build.jks" --ks-pass pass:android --out test.apk aligned.apk
"$root/desktop/.venv/bin/python" "$root/tests/development/session.py" "$work" "$@"
