# On-device temporal development

The local developer accepts 8-bit SDR Camera2 YUV images with per-frame sensor timestamps, exposure times and ISO values. It keeps the base exposure as the reference for framing and moving subjects. The output follows the center crop selected in the viewfinder. The camera saves its sensor JPEG separately. DNG development belongs to a different pipeline.

## Reconstruction

The registration stage builds a four-level luminance pyramid. It maximizes normalized gradient correlation and refines translation on a quarter-pixel grid. It rejects weak correlations and strongly defocused auxiliaries. The middle-tone exposure fit must agree with the reported shutter/ISO ratio. Each 20 × 20 source block receives a motion-confidence estimate. A second luminance and chroma consistency check works per pixel. Failed matches and frame boundaries retain reference pixels.

Samples are converted to linear-light float RGB before they are exposure-normalized and accumulated. A YUV image already includes the device ISP's exposure and tone response, so the resulting radiance estimate is approximate. Underexposed auxiliaries can contribute measurements to clipped reference highlights. A deterministic shoulder maps the result back to SDR. Skin-colored pixels receive restrained saturation. Night processing can reject an isolated bright reference pixel when two aligned exposures independently show a dark neighborhood. A persistent point light passes the same check. Color interpretation follows Camera2's documented SDR default and checks the declared transfer, range and standard. [Camera2 color conventions](https://developer.android.com/reference/android/hardware/camera2/package-summary)

With reconstruction requested, the developer checks for at least three distinct reliable sampling phases with spread along both axes. It combines nearby measured luminance samples with distance-dependent weights, using the reference for unsupported or moving regions. Output is bounded to 4,194,304 pixels. Digital crops above the sampling gain still use interpolation. A motion-free burst with coincident sample phases receives temporal fusion at the working resolution. The method models global translation and rejects local disagreement. Large rotations, parallax, rolling shutter and wide foreground motion can substantially reduce the number of usable observations. Confidence and integer-ratio rejection offer limited protection on repetitive textures.

## Measured on the Galaxy A55

The production Kotlin math ran under Android Runtime on the SM-A556B with the device lock held. The deterministic chart generator supplies known exposures, sampling phases and an independently evaluated target grid. Its moving patch tests a change in subject position between frames. Benchmarks measured two three-frame 1920 × 1440 development calls after smaller chart tests and exclude acquisition, JPEG encoding and file I/O.

| A55 CPU measurement | Run 1 | Run 2 |
|---|---:|---:|
| Registration and confidence | 118.5 ms | 116.7 ms |
| Linear fusion and rendering | 694.7 ms | 700.5 ms |
| Total | 813.2 ms | 817.2 ms |

| Known-reference chart | Baseline | Local output |
|---|---:|---:|
| Static patch, five noisy frames | 31.285 dB single exposure | 39.640 dB |
| Moving patch, five noisy frames | 31.003 dB single exposure, 14.225 dB aligned mean | 34.679 dB |
| Fine texture sampled at five phases, 2× output | 28.976 dB bilinear | 32.966 dB |
| Two bright patches both clipped in base exposure | 255 and 255 | 243.92 and 245.33 |
| Eight neutral-profile RGB patch centers | Exact digital reference | Maximum channel error 1/255 |

The test also checked blur rejection, coincident phases, unsupported alignment, cancellation and retention of a persistent point light. These measurements describe the generated chart. A matched real-world reference is required to quantify the effects of the lens, ISP, actual camera shake and sensor noise on photographic performance. [Device output](evidence/fusion-chart-a55.txt)

![Matched synthetic crops of denoising, moving edges and measured subpixel reconstruction](evidence/fusion-chart-comparison.png)

## Reproduction

Run from the root using the JDK and Android cache configured for the camera build. The host command writes uncompressed comparison crops. The A55 command creates a dedicated temporary test directory, executes the same production functions, and removes that directory.

```sh
tests/fusion/run.sh host /tmp/luma-chart
desktop/.venv/bin/python tests/fusion/comparison.py /tmp/luma-chart /tmp/luma-chart.png
tests/fusion/run.sh RZCX90L84PH
```
