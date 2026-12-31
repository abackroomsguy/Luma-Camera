# Camera2 on the SM-A556B

> Note: the current engine uses the universal runtime `LensPolicy` (see
> [computational-acquisition.md](computational-acquisition.md)). However, the
> measurements below were recorded on a specific SM-A556B and some describe
> earlier builds (including the historical 5× and 2× handoffs). The current
> policy anchors `1.0×` to the selected main camera, uses ultrawide below `1×`,
> and hands off to telephoto modules at their runtime native ratios. Treat the
> ID tables and old handoff points as historical device evidence, not as
> hardcoded behavior.

The Android 17 (API 37) handset returned four IDs to an ordinary application with the runtime CAMERA permission. Each public ID reported an empty physical member set. CameraManager returned an empty set of concurrent camera combinations. The Samsung camera service also listed internal devices. The app opens only IDs returned to its process.

| Public ID | Facing and role | Physical focal length | Largest advertised JPEG | Focus | Stabilization |
|---|---|---:|---|---|---|
| 0 | Rear main | 5.54 mm | 4080 × 3060 | AF off, auto, macro, continuous video and picture. Minimum focus distance 10 diopters | Optical off/on. Video off |
| 1 | Front | 3.72 mm | 3264 × 2448 | Fixed | Off |
| 2 | Rear ultrawide | 1.74 mm | 4000 × 3000 | Fixed | Off |
| 3 | Front | 3.72 mm | 2880 × 1980 | Fixed | Off |

All four report LIMITED hardware level. The public rear IDs advertise burst capture. Neither rear ID exposes a RAW output, MANUAL_SENSOR capability, maximum-resolution pixel array, 50 MP JPEG or independent macro module. Their exposure-compensation range is −3.0 to +2.0 EV in 0.1 EV steps. The device does report numeric exposure and sensitivity ranges. The Pro UI gates manual ISO and shutter on the manual capture capability. Full output sizes and characteristics are in [camera2-device.txt](evidence/camera2-device.txt).

## Zoom and capture (version 1.3 historical behavior)

Version 1.3 used ultrawide below 2×, including 1× and 1.99×, and main from 2× through 100×. Current builds use the runtime policy described above. The table gives calculated framing using measured sensor characteristics. The 0.6× setting uses the full width of ID 2. For the selected lens, divide the requested relative zoom by 0.6 and multiply by the ratio of ultrawide to selected lens focal length per millimeter of sensor width. This keeps the nominal angle of view continuous when the app changes cameras. Main and ultrawide optical centers, distortion correction, and viewpoint differ. The app does not geometrically register the sensors. The 35 mm readout uses sensor-diagonal equivalence and the same digital crop.

| Display zoom | Physical ID | Digital crop of native image | Estimated width of contributing original pixels | Equivalent framing |
|---|---:|---:|---:|---:|
| 0.6× | 2 | 1.000× | 4000 | 13.4 mm |
| 1× | 2 | 1.667× | 2400 | 22.4 mm |
| 1.99× | 2 | 3.317× | 1206 | 44.59 mm |
| 2× | 0 | 1.907× | 2140 | 44.81 mm |
| 10× | 0 | 9.535× | 428 | 224.1 mm |
| 100× | 0 | 95.346× | 43 | 2240.6 mm |

A 1920 × 1440 private camera stream feeds an external OpenGL texture. The renderer samples a centered rectangle into the viewfinder, and at high zoom reads a 160-pixel-wide overview from the same feed. The source stream remains available across the full sensor field. At the handover, a bounded RGB adjustment compares the last sampled scene average and the first frame from the new sensor, then decays over 500 ms. This smooths displayed color and brightness. Saved files retain the camera color response. Standard AE/AWB and the selected Pro controls govern the captures. The preview has fewer source pixels than the full-resolution JPEGs.

Each burst stores every native Samsung JPEG byte-for-byte in MediaStore under `DCIM/A55 Lens`. A separate conventional JPEG uses a center-region decode followed by interpolation to the original pixel dimensions. At native ultrawide framing the original also serves as the display photo. The derivative records the simulated zoom, digital crop, native physical focal length and camera ID in its EXIF description. The 100× photo measured 4080 × 3060, orientation 6, physical focal length 5.54 mm, and a 95.3455× crop. None of the zoom presets adds a physical telephoto lens.

The DNG capture path pairs RAW_SENSOR frames with capture results by sensor timestamp. Its execution requires a device advertising RAW plus a compatible output combination. The A55 could exercise only the JPEG path.

## Device measurements from version 1.0 (10× handoff)

On 2026-12-04 a temporary second app compiled from the camera engine attached a 600 × 800 TextureView to an Activity, opened the real rear cameras, tapped focus, captured in sequence, closed the camera, and reopened it. It took one one-second-window FPS sample per setting using the timestamps of frames swapped to the viewfinder. Capture time runs from the application submitting a burst through inserting its originals and finished local JPEG into MediaStore. Measurements include AE, JPEG encoding, interpolation, and storage. These are individual samples under the available lighting. The run did not measure chart resolution, subject motion accuracy, calibrated exposure continuity, or sustained thermal performance.

| Requested | Camera | Frames saved | Preview FPS | Capture to local save |
|---|---:|---:|---:|---:|
| 0.6× | 2 | 1 | 16.65 | 1076 ms |
| 1× | 2 | 1 | 22.73 | 1052 ms |
| 9.99× | 2 | 3 | 24.95 | 736 ms |
| 10× | 0 | 1 | 29.99 | 830 ms |
| 100× | 0 | 1 | 29.99 | 591 ms |
| 0.6× after return | 2 | 1 | 26.42 | 349 ms |

The renderer produced a navigation bitmap at 9.99×, 10× and 100×. The activity received JPEG URIs for each shot, retained three distinct originals in the 9.99× burst, and measured 26.42 FPS after restart. The 9.99× and 10× readings differ by 0.1% in calculated equivalent framing. A separate main-camera test compared the navigation image in a portrait screenshot against a subsequent EXIF-oriented native JPEG. Grayscale correlation was 0.717 in the same orientation and at most 0.241 among the seven rotated or mirrored alternatives. The scene and handset moved between captures. The initial ultrawide pair had insufficient contrast for registration. Landscape optical alignment remains unmeasured. [Probe log](evidence/camera2-probe.txt)

## Repeat the test

Build the app with `scripts/build-android.sh`, unlock an authorized A55 connected by ADB, and point it at a textured, stationary subject. Run `tests/camera2/run.sh` with the same `JAVA_HOME` and `A55_TOOLS` as the build. The probe installs as a separate test application, writes actual photos into the gallery, and prints its diagnostic output directory. It checks the ID sequence, burst count and resume FPS. You can uninstall the test app with `adb uninstall dev.a55.probe`.

For an optical comparison, hold the handset stationary on a support and capture the same flat, distant target at 1.99× and 2×. Compare the target's size and center position in both local JPEGs. Use an asymmetric target to check landscape and portrait orientation. Move a textured subject through a burst to assess motion handling separately from the stationary comparison.

## Historical device measurements with the 5× handoff

The updated engine ran the probe on the same handset. The gallery received actual JPEGs at every requested setting. Crossing downward from 100× to 4.99× reopened ID 2. At 5× the center crop took approximately 856 pixels across from the 4080-pixel main image, compared with approximately 481 from the ultrawide at 4.99×. These widths describe the geometrical crop. A resolution chart would be needed to measure resolved detail.

| Requested | Camera ID | Original frames | Camera-to-save time | Sampled preview FPS |
|---|---:|---:|---:|---:|
| 0.6× | 2 | 1 | 419 ms | 25.45 |
| 1× | 2 | 1 | 1303 ms | 24.95 |
| 4.99× | 2 | 3 | 766 ms | 24.95 |
| 5× | 0 | 1 | 680 ms | 29.99 |
| 10× | 0 | 1 | 662 ms | 29.99 |
| 100× | 0 | 1 | 852 ms | 29.99 |
| 4.99× on return | 2 | 1 | 743 ms | 26.42 |
| 0.6× on return | 2 | 1 | 378 ms | 24.95 |

The renderer resumed at 26.42 FPS after session teardown. The reported equivalent framing on the two sides of the boundary was 111.81 mm and 112.03 mm. [5× device log](evidence/camera2-probe-v1.1.txt) · [Device inventory from this run](evidence/camera2-device-v1.1.txt)


## Device measurements with the 2× handoff

The physical A55 probe verified 0.6×, 1× and 1.99× on ID 2, then 2×, 10× and 100× on ID 0, and a return to ID 2 at 1.99×. It saved all three ultrawide burst originals at 1.99×. The measured Camera2 geometry gives 44.59 mm equivalent at 1.99× and 44.81 mm at 2×. Both preview and conventional JPEG use the same lens-relative center crop. Lens parallax and sensor/ISP differences still affect registration. [On-device log](evidence/camera2-probe-2x.txt)
