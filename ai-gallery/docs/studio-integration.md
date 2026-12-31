# Luma Gallery development and scoped device checks

Open **Edit → Style** for eight local styles and a strength control. Hold the
image to reveal the source. Save a separate copy when ready. Local grades work
offline. For scene-aware editing, choose **Enhance → Luma Signature** on a
paired Gallery Studio server, choose a style and strength, and queue the
development. The server loads the shared Signature processor from the sibling
camera desktop directory in this checkout. A separate MobileNet checkpoint
enables model-assisted scene classification. The processor uses image
statistics when the checkpoint is unavailable.

Development produces a separate sRGB PNG and its report. The source remains in
MediaStore. **Versions** groups originals and derivatives saved by Luma Camera
and exports made by Gallery. Choose a version to compare before and after, or
send an unwanted derivative to the Android trash after confirmation. The photo
library requires its usual MediaStore read authorization to discover
camera-created media.

The **M43** editor section uses the shared `shared/m43/src` engine. It is
display-referred (packed sRGB ISP pixels), keeps originals and writes an
`M43|...` marker to descriptor, comment and software EXIF fields. A source that
already carries that marker is blocked from M43 re-application while ordinary
edits remain available. See [Luma M43 status](../../docs/m43-progress.md).

On a host running Camera and Gallery Studio under the same user and runtime
directory, the services acquire the same exclusive GPU lease before
restoration. Gallery releases its restoration model at the end of the job
under this shared configuration. Signature style development runs on CPU and
can progress independently of the GPU lease. Gallery retains its existing
device pairing and separate Studio job history.

## Reproduce

From `ai-gallery/`:

```sh
./gradlew :app:assemblePerformance :app:assembleNetworkProbe :app:testDebugUnitTest
(cd desktop && .venv/bin/python -m unittest -v test_service)
```

The EditorProbe generates a synthetic photograph and deletes its own source and
copies when finished. Set the Android SDK, Kotlin compiler, AndroidX
ExifInterface JAR and optional D8 JAR as described in the script. Use only an
explicitly authorized SM-A556B; the script takes `/tmp/a55-adb.lock` through
`LUMA_ADB_LOCK`.

```sh
ADB_SERIAL=<authorized-sm-a556b-serial> LUMA_ADB_LOCK=/tmp/a55-adb.lock \
    bash scripts/test-editor-device.sh
```

The GalleryUiProbe creates 144 synthetic photos in the isolated benchmark
package, refuses Android media read grants, verifies the test collection
contains only its fixtures, and removes those fixtures on completion. Run with
the device unlocked and in portrait orientation, holding the shared lock.

```sh
export ADB_SERIAL=<authorized-sm-a556b-serial>
flock -x /tmp/a55-adb.lock bash -c '
  adb -s "$ADB_SERIAL" install -r -t app/build/outputs/apk/networkProbe/app-networkProbe.apk &&
  adb -s "$ADB_SERIAL" shell am instrument -w studio.luma.gallery.networkprobe/studio.luma.gallery.GalleryUiProbe
'
```

The Gallery service tests exercise authenticated Signature submission,
resumable transfer, progress, output and isolation between credentials. Device
measurements are recorded in [editor.md](editor.md) and
[verification.md](verification.md).
