#!/usr/bin/env bash
# Standalone Android SDK build, with pinned downloads cached in the workspace.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD
cache=${A55_TOOLS:-"$root/.tools"}
mkdir -p "$root/.work/android"
work=$(mktemp -d "$root/.work/android/run-XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$cache/net" "$work" "$root/builds" "$root/.private"
chmod 700 "$root/.private"
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
command -v javac >/dev/null || { echo "Set JAVA_HOME to a JDK 17 or 21 installation."; exit 1; }
fetch() {
    local output=$1 url=$2 sha=$3
    if ! echo "$sha  $output" | sha256sum --status -c - 2>/dev/null; then
        curl --fail --location --retry 2 "$url" -o "$output.part"
        echo "$sha  $output.part" | sha256sum -c -
        mv "$output.part" "$output"
    fi
}
cd "$cache"
fetch build.zip https://dl.google.com/android/repository/build-tools_r35_linux.zip bd3a4966912eb8b30ed0d00b0cda6b6543b949d5ffe00bea54c04c81e1561d88
fetch platform.zip https://dl.google.com/android/repository/platform-35_r02.zip 0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0
fetch kotlin.zip https://github.com/JetBrains/kotlin/releases/download/v2.2.21/kotlin-compiler-2.2.21.zip a623871f1cd9c938946948b70ef9170879f0758043885bbd30c32f024e511714
[[ -x android-15/aapt2 ]] || unzip -qo build.zip
[[ -f android-35/android.jar ]] || unzip -qo platform.zip
[[ -x kotlinc/bin/kotlinc ]] || unzip -qo kotlin.zip
fetch net/okhttp-4.12.0.jar https://repo.maven.apache.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar b1050081b14bb7a3a7e55a4d3ef01b5dcfabc453b4573a4fc019767191d5f4e0
fetch net/okio-jvm-3.6.0.jar https://repo.maven.apache.org/maven2/com/squareup/okio/okio-jvm/3.6.0/okio-jvm-3.6.0.jar 67543f0736fc422ae927ed0e504b98bc5e269fda0d3500579337cb713da28412
fetch net/zxing-core-3.5.3.jar https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar 8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82
fetch exif.aar https://dl.google.com/dl/android/maven2/androidx/exifinterface/exifinterface/1.4.1/exifinterface-1.4.1.aar 17e17a6b86bb54074d3a7ecfa695ab920eaff4cf667a8371ed82e377580cfcf6
unzip -p exif.aar classes.jar > net/exif.jar
sdk="$cache/android-35/android.jar"
bt="$cache/android-15"
src="$root/android/app/src/main"
dep="$cache/net/okhttp-4.12.0.jar:$cache/net/okio-jvm-3.6.0.jar:$cache/net/exif.jar:$cache/net/zxing-core-3.5.3.jar"
fetch r8.jar https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.11.18/r8-8.11.18.jar fbe6f7d59d46d6296919f6cc4793536439921d357c9a6bbf45ea4acc3c8736a7
cd "$work"
mkdir -p assets/licenses
cp -R "$src/assets/." assets/
if [[ -d "$root/shared/m43/assets" ]]; then
    mkdir -p assets/m43
    cp -R "$root/shared/m43/assets/." assets/m43/
fi
cp "$cache/kotlinc/license/"{LICENSE,NOTICE,COPYRIGHT}.txt assets/licenses/
cp "$cache/kotlinc/license/third_party/"{gwt_license,threetenbp_license,guava_license,boost_LICENSE}.txt assets/licenses/
unzip -p "$cache/exif.aar" META-INF/androidx/exifinterface/exifinterface/LICENSE.txt > assets/licenses/androidx-exif.txt
unzip -q "$cache/net/okhttp-4.12.0.jar" okhttp3/internal/publicsuffix/{NOTICE,publicsuffixes.gz}
"$bt/aapt2" compile --dir "$src/res" -o resources.zip
"$bt/aapt2" link -I "$sdk" --manifest "$src/AndroidManifest.xml" -A assets resources.zip -o base.apk
"$cache/kotlinc/bin/kotlinc" "$src/java" "$root/shared/m43/src" -jvm-target 1.8 -cp "$sdk:$dep" -d camera.jar
java -cp "$cache/r8.jar" com.android.tools.r8.D8 --min-api 31 --lib "$sdk" --output dex.zip camera.jar "$cache/kotlinc/lib/kotlin-stdlib.jar" "$cache/net/"*.jar
unzip -o dex.zip 'classes*.dex'
zip -q -0 base.apk classes*.dex okhttp3/internal/publicsuffix/*
"$bt/zipalign" -f 4 base.apk aligned.apk
key="$root/.private/device-build.jks"
if [[ ! -f $key ]]; then
    (umask 077; keytool -genkeypair -keystore "$key" -storepass android -keypass android -alias local -keyalg RSA -keysize 3072 -validity 3650 -dname 'CN=A55 Lens Local Build')
fi
apk=${LUMA_APK_OUTPUT:-"$root/builds/a55-lens.apk"}
mkdir -p "$(dirname "$apk")"
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false --out signed.apk aligned.apk
"$bt/apksigner" verify --verbose signed.apk
mv signed.apk "$apk"
sha256sum "$apk"
