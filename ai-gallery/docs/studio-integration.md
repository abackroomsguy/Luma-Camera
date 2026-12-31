# Luma Gallery development and scoped device checks

Open **Edit → Style** for eight local styles and a strength control. Hold the image to reveal the source. Save a separate copy when ready. Local grades work offline. For scene-aware editing, choose **Enhance → Luma Signature** on a paired Gallery Studio server, choose a style and strength, and queue the development. The server loads the shared Signature processor from the sibling camera desktop directory in this checkout. A separate MobileNet checkpoint enables model-assisted scene classification. The processor uses image statistics when the checkpoint is unavailable.

Development produces a separate sRGB PNG and its report. The source remains in MediaStore. **Versions** groups originals and derivatives saved by Luma Camera and exports made by Gallery. Choose a version to compare before and after, or send an unwanted derivative to the Android trash after confirmation. The photo library requires its usual MediaStore read authorization to discover camera-created media.

On a host running Camera and Gallery Studio under the same user and runtime directory, the services acquire the same exclusive GPU lease before restoration. Gallery releases its restoration model at the end of the job under this shared configuration. Signature style development runs on CPU and can progress independently of the GPU lease. Gallery retains its existing device pairing and separate Studio job history.

## Reproduce

From `ai-gallery/`:

```sh
./gradlew :app:assemblePerformance :app:assembleNetworkProbe :app:testDebugUnitTest
(cd desktop && .venv/bin/python -m unittest -v test_service)
```

The EditorProbe generates a synthetic photograph and deletes its own source and copies when finished. Set the Android SDK, Kotlin compiler, AndroidX ExifInterface JAR and optional D8 JAR as described in the script.

```sh
ADB_SERIAL=PIXEL_SERIAL LUMA_ADB_LOCK=/tmp/luma-pixel-adb.lock bash scripts/test-editor-device.sh
```

The GalleryUiProbe creates 144 synthetic photos in the isolated benchmark package, refuses Android media read grants, verifies the test collection contains only its fixtures, and removes those fixtures on completion. Run with the device unlocked and in portrait orientation.

```sh
export ADB_SERIAL=PIXEL_SERIAL
flock -x /tmp/luma-pixel-adb.lock bash -c '
  adb -s "$ADB_SERIAL" install -r -t app/build/outputs/apk/networkProbe/app-networkProbe.apk &&
  adb -s "$ADB_SERIAL" shell am instrument -w studio.luma.gallery.networkprobe/studio.luma.gallery.GalleryUiProbe
'
```

Use `/tmp/a55-adb.lock` with the Galaxy A55 serial to test that device independently.

## Pixel 10 result

The isolated editor test completed on Android API 37. The 1120 × 747 preview renderer took 106.7 ms on the first run and 49.0–49.8 ms over four subsequent runs. JPEG, PNG and WebP export took 157, 192 and 204 ms respectively, including pixel decode and EXIF checks for the synthetic fixture. Each derivative retained the test EXIF fields and the source SHA-256 stayed unchanged. The Gallery service tests exercised authenticated Signature submission, resumable transfer, progress, output and isolation between credentials.

The Gallery scrolling probe initially stopped before launching the UI because fixture inserts returned aliased MediaStore URIs. The rebuilt probe uses the primary-volume URI directly. The Pixel disconnected before the rerun, leaving scroll timing unmeasured.
