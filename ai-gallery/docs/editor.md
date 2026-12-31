# Editing photographs

Open a photograph and choose **Edit**. Select a tool family, then an adjustment. Tap its numeric value to reset that adjustment. Press and hold the photograph to inspect the original. Undo and redo retain up to 100 operations during the session. The last committed recipe is stored privately per source URI and restored when the photograph is reopened.

**Geometry** trims each edge independently, rotates in quarter turns, straightens up to 15°, and corrects horizontal or vertical keystone distortion. Straightening crops the exposed corners. **Light** combines linear-light exposure with tonal ranges. **Color** includes independent temperature, tint, saturation and vibrance. **Detail** offers edge sharpening, residual-based smoothing, local contrast, atmospheric contrast and vignette. **Curves** provides master and per-channel three-anchor curves. **HSL** interpolates hue, saturation and lightness around eight color sectors. **M43** provides the shared G7-inspired Photo Style family with strength and per-style adjustments; it is a display-referred ISP adaptation, not a measured Panasonic RAW matrix, and is blocked on files that already carry an `M43|...` EXIF marker so a render cannot be applied twice. **Looks** includes presets and a file picker for RGB 3D .cube LUTs of size 2–65 with trilinear interpolation.

During a slider drag the longest preview edge is 560 pixels. The settled preview uses up to 1120 pixels. New values queue behind the current background render, and intermediate slider values can be skipped. Portrait places tools below the image. Landscape puts them alongside it.

**Save copy** opens format, quality and resolution options. Each export starts a fresh decode of its input, renders on a background dispatcher and inserts a pending MediaStore row under `Pictures/AI Gallery/Edits/`. The exporter publishes that row after encoding and metadata transfer succeed. Failed exports clean up the row they created. Reductions specify a maximum input long edge before crop. Available RAM constrains very large full-resolution exports, particularly geometry operations requiring a second bitmap.

The editor uses an 8-bit sRGB working space, converts recognized input profiles through Android ImageDecoder, and normalizes EXIF orientation. Edited copies carry selected capture metadata, including camera, lens, exposure, dates and rights where present. Wide-gamut/HDR output, gain maps and embedded RAW development data are outside this renderer. Originals retain their original file bytes.

## Verification on the Galaxy A55

The self-targeted instrumentation package created a synthetic JPEG with a camera model EXIF tag, rendered three new MediaStore items and deleted its own fixtures. It checked output dimensions after rotation, copied model, normalized orientation and SHA-256 identity of the source after each export. It also checked neutral preview identity, source pixel preservation during adjustment, crop dimensions and rotation dimensions.

Measured on Samsung SM-A556B, SDK 37, 2026-12-04. The input was 1120 × 747. The output timing includes re-opening the result for assertions and hashing the source. These are elapsed operation times. UI frame timing uses a separate profiling procedure.

| Operation | Measured time |
| --- | ---: |
| Settled preview with highlights, saturation, sharpness and vignette, first run | 108.78 ms |
| Same settings, four subsequent runs | 65.83, 63.52, 57.13, 62.50 ms |
| JPEG export and verification | 180.56 ms |
| PNG export and verification | 184.73 ms |
| WebP export and verification | 201.06 ms |

The pure JVM suite checks neutral rendering on 4096 random ARGB inputs, exposure with desaturation, 1024 trilinear LUT samples and malformed LUT rejection. All four tests passed.

Run the JVM tests with `./gradlew :app:testDebugUnitTest`. Run `scripts/test-editor-device.sh` with an authorized ADB device, JDK 17+, Android platform 35, build tools 35.0.0, Kotlin compiler and the AndroidX ExifInterface 1.4.1 classes JAR. Set `ANDROID_HOME`, `KOTLIN_HOME` and `EXIF_JAR`. Set `R8_JAR` to R8 8.11.18 for Kotlin 2.2.21. The probe installs as `studio.luma.gallery.editortest` and needs no gallery permissions.
