#!/usr/bin/env bash
# Host-side discovery, main-relative zoom, seamless routing and macro policy tests.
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
out=$(mktemp -d "${TMPDIR:-/tmp}/luma-camera-policy-XXXXXX")
trap 'rm -rf -- "$out"' EXIT
"$kotlinc" \
    "$root/android/app/src/main/java/dev/a55/lens/CameraLensPolicy.kt" \
    "$root/tests/camera-policy/CameraPolicyHostTest.kt" \
    -include-runtime -d "$out/policy-test.jar"
java -jar "$out/policy-test.jar"
