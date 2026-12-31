#!/usr/bin/env bash
# Host-side M43 engine and flash-interlock tests. No device, no ADB, no camera.
set -euo pipefail
cd "$(dirname "$0")/../.."
root=$PWD
tools=${A55_TOOLS:-"$root/.tools"}
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
command -v java >/dev/null || { echo "Set JAVA_HOME to a JDK 17 or 21 installation."; exit 1; }
kotlinc=${KOTLINC:-"$tools/kotlinc/bin/kotlinc"}
if [[ ! -x $kotlinc ]]; then
    echo "kotlinc not found at $kotlinc; set KOTLINC or A55_TOOLS." >&2
    exit 1
fi
out=$(mktemp -d "${TMPDIR:-/tmp}/luma-m43-test-XXXXXX")
trap 'rm -rf -- "$out"' EXIT
"$kotlinc" \
    "$root/shared/m43/src" \
    "$root/android/app/src/main/java/dev/a55/lens/FlashSafety.kt" \
    "$root/tests/m43/M43HostTest.kt" \
    -include-runtime -d "$out/m43-test.jar"
java -jar "$out/m43-test.jar"
"$kotlinc" \
    "$root/android/app/src/main/java/dev/a55/lens/FlashSafety.kt" \
    "$root/tests/m43/FlashSafetyHostTest.kt" \
    -include-runtime -d "$out/flash-safety-test.jar"
java -jar "$out/flash-safety-test.jar"
"$kotlinc" \
    "$root/shared/m43/src" \
    "$root/ai-gallery/app/src/main/java/studio/luma/gallery/M43Edit.kt" \
    "$root/tests/m43/M43GalleryIntegrationTest.kt" \
    -include-runtime -d "$out/gallery-m43-test.jar"
java -jar "$out/gallery-m43-test.jar"
