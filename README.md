# Luma Camera and Luma Gallery

Luma Camera is a native Kotlin Camera2 still and video camera with a
Vivo-inspired viewfinder, a curved zoom wheel, on-device computational
photography and an optional paired desktop processor. Luma Gallery is a
companion Android gallery/editor and desktop restoration service.

Both apps are built around runtime capability discovery. No camera ID, lens
role, focal length or sensor profile is hardcoded: Luma reads Camera2
characteristics, selects a main camera, classifies additional rear modules by
their measured field-of-view ratio, and degrades gracefully when a camera is
missing, permission is denied, a stream is unsupported or a device disconnects.

## Camera highlights

- **Runtime lens topology:** `1.0×` always means the selected main camera.
  Ultrawide, telephoto and macro candidates are derived from runtime focal
  length/sensor geometry, available streams and minimum focus distance.
- **Continuous zoom:** framing is preserved across optical switches by cropping
  each module relative to the main camera. Logical multi-camera devices can use
  Camera2 seamless zoom when the advertised range covers the optical widest
  lens; otherwise Luma pins physical streams and falls back to digital zoom.
  If a vendor restricts a logical or pinned physical camera ID to privileged
  clients, Luma falls back to an equivalent standalone camera discovered at
  runtime instead of failing the preview.
- **Automatic macro:** a discovered close-focus module is only selected after
  sustained close-focus AF evidence (with hysteresis, dwell and cooldown), and
  only when it advertises a genuinely closer focus distance than the main
  camera. An auxiliary camera is never assumed to be macro.
- **Computational photography:** Instant, Smart, Maximum and Desktop Ultra
  still modes; optional multi-frame YUV fusion, local Signature development,
  on-device GL preview restoration, burst capture and RAW/DNG handoff where the
  device actually advertises RAW output. On the tested SM-A556B,
  Camera2 exposes neither `RAW_SENSOR` nor manual sensor controls; those paths
  stay gated on runtime capabilities.
- **Luma M43 styles:** a shared G7-inspired Photo Style family used in the
  camera preview/export and in Luma Gallery. Built-in styles are documented
  visual approximations, not measured Panasonic color matrices. They operate
  on display-referred ISP output only, preserve originals, write separate
  derivatives and refuse double application via EXIF markers. See
  [Luma M43 status and limitations](docs/m43-progress.md).
- **Video:** H.264 recording with pause/resume, 720p/1080p, optional microphone
  audio, zebra/false-color exposure guides, horizon lock and an optional
  horizon shutter priority controller on supported devices.

## Install and use

Prebuilt APKs are checked into `builds/a55-lens.apk` (camera) and
`ai-gallery/dist/luma-gallery.apk` (gallery). Android 12 (API 31) or later is
required. Install with ADB or sideload:

```sh
adb install -r builds/a55-lens.apk
adb install -r ai-gallery/dist/luma-gallery.apk
```

The checked-in APKs are signed for local sideloading. A clean checkout
generates a fresh signing key under `.private/device-build.jks`; updates to an
existing installation must use the same key (or uninstall first). The key is
ignored by Git and must never be committed.

Grant camera access on first launch. **Settings → Camera diagnostics** shows the
discovered cameras, policy modules, zoom range and active route. **Settings →
Computational photography** selects the still pipeline. **Settings → Camera
diagnostics** and **Capture metadata sidecars** write diagnostics to
`Download/A55 Lens`. Photos are saved to `DCIM/A55 Lens`.

The camera's **Pro** controls are gated per device. Tap the viewfinder to focus
and meter, drag vertically for exposure compensation, and use the zoom wheel,
presets or pinch gesture for framing. The high-zoom inset previews the wider
scene. A separate gallery viewer opens the selected MediaStore URI in Luma
Gallery when installed.

### Luma M43 quick guide

Choose a style and strength in the camera's M43 controls or in **Luma Gallery →
Edit → M43**. Styles match the G7 Photo Style family (Standard, Natural, Vivid,
Scenery, Portrait, Monochrome, plus video-oriented Cinelike D/V), with
adjustments for contrast, saturation, sharpness, noise reduction, highlights,
shadows, temperature and tint. Derived files keep the capture and carry an
`M43|...` marker in EXIF. Re-applying M43 to a marked file is blocked. See
[Luma M43 status](docs/m43-progress.md) for the measured-vs-inspired distinction.

## Build from source

### Camera APK

Requirements: Linux, JDK 17 or 21, `curl`, `zip` and `unzip`. The build script
downloads and SHA-256-verifies a pinned Android SDK platform/build-tools,
Kotlin compiler, AndroidX ExifInterface, OkHttp, Okio, ZXing and R8 into
`.tools/` (or `$A55_TOOLS`), compiles the shared Kotlin sources and signs the
APK.

```sh
export JAVA_HOME=/path/to/jdk
scripts/build-android.sh
```

The default output is `builds/a55-lens.apk`; set `LUMA_APK_OUTPUT` to write
elsewhere. The signing key is created at `.private/device-build.jks` if absent.
`shared/m43/src` is compiled into both camera and gallery; there is no network
dependency at runtime for local M43 processing.

### Gallery APK

Requirements: JDK 17 or 21, Android SDK Platform 35 and Build Tools 35.0.0.
Create `ai-gallery/local.properties` with `sdk.dir=/path/to/android-sdk`, then:

```sh
cd ai-gallery
./gradlew :app:assemblePerformance :app:testDebugUnitTest
```

The performance APK is optimized with R8, non-debuggable and written to
`app/build/outputs/apk/performance/app-performance.apk`. The Gradle build is
reproducible from the pinned wrapper and dependency versions; the checked-in
APK is a convenience artifact.

### Desktop processor

The optional `desktop/` service pairs with the camera over authenticated TLS
and supplies restoration, Signature development, DNG development and guided
zoom restoration. See [desktop/README.md](desktop/README.md). Luma Gallery's
separate desktop service provides its own restoration/Signature pipeline and
is documented in [ai-gallery/README.md](ai-gallery/README.md). Neither service
is required for local capture, editing, M43 or gallery use.

Pair on a trusted LAN first. A manually entered host must be reachable on TCP
8743 (camera) or 8766 (gallery); both clients verify the desktop certificate
pin and store tokens in Android Keystore. Do not expose either service to the
public Internet without TLS, authentication and a deliberate forwarding or VPN
design.

## Verification

Host-side tests require no phone or camera:

```sh
A55_TOOLS="$PWD/.tools" tests/camera-policy/run.sh
A55_TOOLS="$PWD/.tools" tests/m43/run.sh
desktop/.venv/bin/python calibration/g7_calibrate.py --self-test
(cd ai-gallery && ./gradlew :app:testDebugUnitTest --offline)
(cd desktop && .venv/bin/python -m unittest -v test_server test_signature test_raw)
```

Physical device tests are limited to an explicitly authorized SM-A556B. They
verify `ro.product.model` before touching the device, hold the shared
`/tmp/a55-adb.lock` exclusively, and write fixtures only to their own test
packages/caches. Pass the serial explicitly:

```sh
export LUMA_TEST_SERIAL=<authorized-sm-a556b-serial>
tests/camera2/run.sh
tests/zoom/run.sh "$LUMA_TEST_SERIAL"
tests/acquisition/run.sh /tmp/luma-acquisition-report
TEST_DNG=1 tests/development/run.sh "$LUMA_TEST_SERIAL"
```

No physical flash or torch testing is permitted without separate explicit
authorization and safety review; the camera's flash/torch interlock stays
fail-closed. See [docs/work-log.md](docs/work-log.md), [docs/camera2.md](docs/camera2.md)
and [ai-gallery/docs/verification.md](ai-gallery/docs/verification.md) for
measured evidence and honest limitations.

## Documentation

- [Computational still acquisition](docs/computational-acquisition.md)
- [Computational photography pipeline and limits](docs/computational-photography.md)
- [Luma M43 status and limitations](docs/m43-progress.md)
- [Luma M43 calibration toolkit](calibration/README.md)
- [Viewfinder and preview measurements](docs/preview.md)
- [Camera2 inventory and universal lens policy notes](docs/camera2.md)
- [Burst fusion and reconstruction](docs/fusion.md)
- [RAW_SENSOR / DNG development](docs/raw-sensor.md)
- [Original Vivo Camera compatibility investigation](docs/compatibility.md)
- [Desktop processing](desktop/README.md)
- [Luma Gallery](ai-gallery/README.md)
- [Implementation log](docs/work-log.md)

## License

MIT; see [LICENSE](LICENSE). Third-party components and optional model packages
retain their own licenses. The original Vivo Camera APK is not part of the
licensed source tree and is ignored by Git; comparison evidence is documented
for interoperability research only.
