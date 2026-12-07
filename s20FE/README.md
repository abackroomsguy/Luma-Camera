# Luma Camera for Galaxy S20 FE

This build recognizes Samsung model families SM-G780 and SM-G781. It uses
0.5× as the ultrawide preset, 1× as the main-camera preset, and each accessible
telephoto module's Camera2-derived field of view as its switch point. Below 1×
the ultrawide uses its widest available framing whenever the requested framing
would exceed the sensor's view. The focal-length readout tracks that limit.

If Samsung's firmware hides the telephoto from public Camera2, Luma continues
zooming digitally on the main camera. Check **Camera settings → Camera
diagnostics** for the reported modules. Android 12 or later is required.

Rebuild from the repository root with a JDK 17 or 21.

```sh
LUMA_APK_OUTPUT="$PWD/s20FE/luma-camera-s20fe.apk" scripts/build-android.sh
```
