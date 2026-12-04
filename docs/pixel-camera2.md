# Pixel 10 Camera2 capabilities and lens routing

Measured on a Google Pixel 10 running Android 17 (API 37). The [capability dump](evidence/pixel-camera2/capabilities.txt) includes active arrays, YUV and JPEG sizes, RAW streams, AF modes, AE compensation, dynamic range, camera extensions, high-speed video modes and concurrent camera sets. Public Camera2 ID `0` is rear logical and contains `2`, `3`, `4`. Public ID `1` is front logical and contains `5`, `6`. Camera2 advertises concurrent `{0, 1}`. Luma's shooting interface currently uses the rear logical group.

| Rear module | Physical ID | Actual focal length / aperture | Full JPEG and RAW reported | Autofocus / OIS | Manual sensor |
| --- | --- | --- | --- | --- | --- |
| Ultrawide | `3` | 1.854 mm / f/2.2 | 4208 × 3120 | fixed AF mode / off | ISO 52–5000, 11.55 µs–16 s |
| Main | `2` | 4.53 mm / f/1.7 | 4000 × 3000 | continuous AF / on | ISO 30–7518, 56.97 µs–16 s |
| Telephoto | `4` | 14.2 mm / f/3.05 | 3976 × 2736 | continuous AF / on | ISO 48–4615, 46.38 µs–16 s |

Camera2 reports no maximum-resolution sensor map on this build. The logical rear advertises standard and HLG10 dynamic range profiles and 1080p high-speed modes at 120 and 240 fps. These are framework-reported capabilities, separate from Luma's verified photo pipeline. The selected preview is 1920 × 1440 at 15–30 fps. Actual sustained samples after warm-up were 28.85–30.05 camera fps in this run. The GPU reported PowerVR D-Series DXT-48-1536, OpenGL ES 3.2 and compute support. These measurements cover the native preview, with local AI disabled in this probe.

## Lens selection and framing

- From the measured ultrawide minimum of approximately 0.556× through any zoom below 2.0×, Luma pins the preview and still outputs to ID `3`.
- At 2.0× through any zoom below 6.0×, it pins to ID `2`.
- At 6.0× through 100×, it pins to ID `4`.

The original physical JPEG and RAW retain the uncropped sensor field. The developed JPEG and desktop job use a center crop derived from the sensor width and actual focal length, referenced to the main module. The GPU preview compensates for Camera2's 4:3 stream crop on the wider telephoto sensor. The zoom readout uses a common main-referenced equivalent focal length for continuous horizontal framing. The sidecar records the actual physical focal length separately. Exact pixel alignment between modules can still vary with lens distortion, stabilization, subject distance and parallax. The existing display color transition applies to preview only.

A Camera2 physical capture result must identify the requested module for a pinned still. Preview readiness waits for a verified physical metadata result and a rendered camera frame. Rapid gestures debounce session changes while the zoom UI updates immediately. A lens change reconfigures the output session on the existing logical device. The tested Pixel advertised a logical HAL zoom range of 0.556×–20×. Luma uses whole physical frames and app-side digital cropping through 100×.

## Reproduction and measured results

Build the Android app to provision the local SDK and signing key. Run `tests/pixel-camera2/run.sh SERIAL true` with the authorized Pixel serial. Set `A55_TOOLS` and `JAVA_HOME` if using tool caches outside the repository. The test takes `/tmp/luma-pixel-adb.lock` across installation, launch, capture and evidence retrieval. Test images are scoped to the dedicated probe's app directory. The script prints the directory containing the Camera2 diagnostics and PID-filtered log.

The [test log](evidence/pixel-camera2/routes.log) records the first route probe. It verified physical still metadata and files at 0.6×, 1×, 1.99×, 2×, 5.99×, 6×, 10× and 100×, and verified the return to main then ultrawide. The 2× original JPEG was accompanied by a DNG. The 6× burst saved three originals in 601 ms. Single-frame request-to-file latency was 394–590 ms with a derived JPEG. Four switch-to-render samples were 452 ms (ultrawide→main), 487 ms (main→telephoto), 444 ms (telephoto→main) and 384 ms (main→ultrawide). These are single-run observations on one test scene. The log predates the preview aspect and common-equivalent readout correction. The correction is calculated from the reported sensor and stream geometry and awaits a second physical test.
