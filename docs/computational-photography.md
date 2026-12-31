# Computational still photography

Luma keeps the existing Camera2 preview, video session, on-device GL preview enhancement, Pro controls, zoom wheel and paired HTTPS queue. The camera, renderer, still writer and photographic developer have separate execution threads. The UI can display the first full-resolution original as soon as the writer publishes it. A developed photo has a separate MediaStore URI. In the camera gallery, **Hold for original** displays the framing-matched camera capture.

| Processing mode | Shutter behavior |
|---|---|
| Instant | One normal camera exposure. The original keeps its full dimensions and camera EXIF. Digital zoom can add a separate crop. |
| Smart | Chooses a short burst using the reference exposure and histogram, the gyroscope and thermal status. Substantial motion or severe heat selects a single still. |
| Maximum | Allows a longer burst and adaptive HDR. With reconstruction off, a confidently registered full-size JPEG can supply native spatial detail while applying the burst's lower-frequency color and exposure. Poor registration retains the YUV development. |
| Desktop Ultra | Develops locally and can send original frames through the existing authenticated queue. Automatic sending requires explicit opt-in. The desktop returns a separate file. |

Photo mode has Natural, Luma Signature, Neutral and Vivid local YUV rendering, an adjustable strength, adaptive HDR, handheld Night and an optional subpixel reconstruction setting. Explicit Burst and Pro retain their previous shutter behavior. One local development job runs at a time. While it runs, a subsequent still can use the single-frame path. Tap the capture status during a computational burst to cancel. Already published originals remain available. **Settings → Camera diagnostics** shows capture measurements, processing decisions, dimensions, the active lens and timings.

## Where the detail comes from

- **Sensor JPEG** preserves the original encoder bytes. The two A55 rear cameras supplied 4000×3000 and 4080×3060 JPEGs on this build. The optional digital crop preserves the requested field of view.
- **YUV fusion** uses separate, timestamp-matched Camera2 measurements from the same exposures as the original JPEGs. Both tested A55 lenses produced 1920×1440 YUV. Metadata records the frame count, exposure, ISO, accepted alignments and measured rate. YUV values have already passed through the phone ISP. The developer converts them to approximate linear light for fusion.
- **Multi-frame reconstruction** uses measured subpixel phase diversity. Unsupported regions fall back to reference information. The digital view at high magnification includes interpolation. The phase check, motion gating, defocus rejection and highlight behavior have known-reference chart tests. [Fusion and comparisons](fusion.md)
- **Full-size Maximum development** estimates a range-limited, low-frequency correction from the burst and applies it to the high-resolution camera JPEG only when image gradients agree after registration. Fine detail in this version comes from the full-size ISP image. Diagnostics identify this path separately. [Orientation and detail tests](evidence/a55-fullsize-compositor.txt)
- **Sensor RAW** requires a real Bayer output, matched metadata and usable calibration. Luma archives the DNG before optional local development. The local developer uses a bounded mosaic and calibrated demosaicing, then produces a separate SDR JPEG. Desktop DNG development runs through LibRaw. The A55 exposes no RAW_SENSOR output. The Android-to-desktop DNG transfer check used a generated DNG. [DNG comparison crops and measurements](evidence/raw-chart.json) · [A55 paired transfer](evidence/a55-synthetic-dng-transfer.txt)
- **Desktop restoration** retains SwinIR, Real-ESRGAN and the Signature development route. Stronger restoration can infer plausible features. Real-ESRGAN is an explicit Extreme-mode choice. Camera acquisition and automatic upload have independent controls. [Desktop installation, models and measurements](../desktop/README.md)

Local Signature estimates scene percentiles, broad color groups and neutrals from the reference. It uses a coarse brightness-guided field to protect sky-like highlights and gently lift darker regions. It limits white balance corrections and saturation on skin-like colors. This deterministic local renderer does not require network access. The paired desktop has an additional offline scene classifier and a separate rendering recipe.

## Validation scope

The A55 was tested over serial-targeted ADB with an exclusive lock. The user-facing shutter tests repackage the release DEX into an isolated test application so pairing, history and settings on the camera installation stay private. The scripts use generated inputs or media created by their own shutter actions. [Full camera inventory and acquisition tests](computational-acquisition.md) · [Synthetic known-reference comparison crops](evidence/fusion-chart-comparison.png)

The initial A55 gesture run measured 379 ms cold launch and 162 ms hot resume. Of 354 UI frames, two exceeded their Android deadlines. UI-observed physical handoffs took 668–1,275 ms in that run. The camera must reopen the A55's two independent rear devices. These figures describe a particular run on this firmware. [Baseline gesture timings](evidence/a55-zoom-baseline.txt)

A55 tests cover the available indoor scene, anti-ghosting and subpixel charts, real burst timing, an injected motion fallback, JPEG retention and short video capture. They do not establish parity with Google's processing, outdoor wildlife or aircraft tracking, calibrated color accuracy of either physical lens, or sustained thermal behavior across a full shooting session. The global translation model rejects unreliable samples but cannot rectify general rolling shutter, parallax or arbitrary moving subjects. Local SR is experimental. Full-size JPEG detail transfer is conditional. The app requests a hardware ZSL hint on eligible cameras. It has no application-managed pre-shutter RAW ring. No public reprocessing support was reported by the A55.

## Reproducing tests

Set `JAVA_HOME` and `A55_TOOLS` as described in the root build instructions, and export `LUMA_TEST_SERIAL` for the authorized SM-A556B. Commands below target that A55 or run entirely on the desktop.

```sh
scripts/build-android.sh
tests/computational/run.sh
tests/acquisition/run.sh /tmp/luma-acquisition-check
tests/zoom/run.sh "$LUMA_TEST_SERIAL"
tests/camera2/run.sh
tests/fusion/run.sh device
tests/full-size/run.sh
TEST_DNG=1 tests/development/run.sh "$LUMA_TEST_SERIAL"
(cd desktop && .venv/bin/python -m unittest -v test_server test_signature test_raw)
```

For a future authorized flagship, record its physical stream IDs and calibrated field of view, test the actual preview/JPEG/YUV/RAW combinations, and verify both directions of every transition using per-physical capture results. Photograph a controlled high-contrast chart, flat dark patches and a moving target at matched framing and exposure. Verify DNG orientation, CFA, white balance and noise calibration against a trusted independent developer. Record full-resolution source retention, motion rejection, any negotiated fallback, UI timing and a sustained temperature trace before enabling more expensive defaults. A published high-speed or maximum-resolution camera configuration requires a compatible test session of its own.
