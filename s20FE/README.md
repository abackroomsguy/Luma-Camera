# Luma Camera for Galaxy S20 FE

This directory holds a legacy prebuilt APK artifact. Current source builds use
the universal runtime lens policy rather than model-name recognition: `1.0×`
anchors the selected main camera, ultrawide is used below `1×` when exposed,
and telephoto modules are selected at their runtime native ratio. Framing uses
each module's actual field of view. Below `1×` the ultrawide uses its widest
available framing; the focal-length readout tracks that limit.

If Samsung's firmware hides the telephoto from public Camera2, Luma continues
zooming digitally on the main camera. Check **Camera settings → Camera
diagnostics** for the reported modules. Android 12 or later is required.

Rebuild from the repository root with a JDK 17 or 21.

```sh
LUMA_APK_OUTPUT="$PWD/s20FE/luma-camera-s20fe.apk" scripts/build-android.sh
```
