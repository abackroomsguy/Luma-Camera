# Luma Camera & Luma Gallery
**Luma Camera** is a Kotlin Camera2 app for Android with a curved zoom wheel, computational photography 
modes, and video recording. **Luma Gallery** is its companion gallery and editor. Nothing is hardcoded—both 
apps automatically detect your phone's cameras, lenses, and supported features at runtime.
## Features
- **Smart Lens Switching:** Automatically detects ultrawide, telephoto, and macro lenses and keeps framing 
smooth while zooming. - **Computational Photography:** Instant, Smart, Maximum, and Desktop Ultra photo 
modes, plus burst capture, multi-frame fusion, and RAW/DNG where supported. - **Luma M43 Styles:** Lumix G 
series inspired photo styles (Standard, Natural, Vivid, Scenery, Portrait, Monochrome, Cinelike D/V) that 
save as copies and keep your originals untouched. - **Video:** 720p/1080p H.264 recording with pause/resume, 
optional audio, exposure guides, and horizon lock.
  <small>quick note: horizon lock will crop your sensor (zoom in a bit)</small> - **Optional Desktop Sync:** 
Pair with the `desktop/` app over your local Wi-Fi for extra restoration and RAW processing.
## Install
Requires **Android 12+**. Install the prebuilt APKs with ADB or sideload them directly: ```sh adb install -r 
builds/a55-lens.apk adb install -r ai-gallery/dist/luma-gallery.apk ```
## Build from Source
### Camera APK
Requires **Linux**, **JDK 17 or 21**, `curl`, `zip`, and `unzip`. The script downloads the needed SDK/build 
tools automatically. ```sh export JAVA_HOME=/path/to/jdk scripts/build-android.sh ``` Output: 
`builds/a55-lens.apk`
### Gallery APK
Requires **JDK 17 or 21**, **Android SDK Platform 35**, and **Build Tools 35.0.0**. Create 
`ai-gallery/local.properties` with `sdk.dir=/path/to/android-sdk`, then run: ```sh cd ai-gallery ./gradlew 
:app:assemblePerformance :app:testDebugUnitTest
``` Output: `ai-gallery/app/build/outputs/apk/performance/app-performance.apk`
## License
MIT — see [LICENSE](LICENSE).
