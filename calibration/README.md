# Luma M43 calibration toolkit

The Luma M43 Photo Styles shipped in `shared/m43` are **visually-inspired
approximations** derived from public G7 manual descriptions. They are not
Panasonic sensor matrices. This directory keeps measured G7 RW2/JPEG analysis
separate from those built-in profiles.

## Paired reference data

`calibration/data/g7/` is a local, ignored corpus of matched Panasonic G7
`.RW2` + `.JPG` pairs (same stem). The source files are large, are not required
to build or install Luma, and are intentionally excluded from Git. Supply your
own matched pairs in that directory or pass `--input`.

## Run

Use a Python environment with NumPy, Pillow, OpenCV and rawpy (the repository's
`desktop/.venv` has these):

```bash
desktop/.venv/bin/python calibration/g7_calibrate.py --self-test
desktop/.venv/bin/python calibration/g7_calibrate.py
```

The command writes:

- `calibration/out/g7-measured.json` — measured pairwise transfer, source
  hashes, alignment confidence, fit coefficients, residual error and provenance.
- optional `--cube calibration/out/g7-measured.cube` — a 33³ `.cube` sampled
  from the measured transfer for inspection only.

Source RAW and JPEG bytes are never modified.

## What the fit means — and does not mean

The tool decodes each RW2 through LibRaw/rawpy (camera white balance, sRGB
output, automatic brightening) and aligns the in-camera JPEG against it with an
ECC affine transform. It then fits a 3×3 linear-light matrix plus offset and
reports 8-bit code-value error before and after fitting.

- It measures how far **LibRaw's G7 baseline** differs from **Panasonic's G7
  JPEG rendering** on the supplied pairs.
- A global linear fit does not capture local demosaic, sharpening, noise
  reduction, lens corrections or tone curves. If residual error exceeds the
  acceptance rule (`fitted_mae_code <= 8` and better than baseline), the JSON
  sets `usable_for_release_profile: false` and must not be presented as a
  calibrated color profile.
- It is **not** a Panasonic RAW matrix and must never be applied to Samsung
  A55 or other non-Panasonic ISP JPEGs.
- A calibrated reflectance chart under controlled illuminants would be needed
  before claiming colorimetric G7 reproduction. Until then the built-in styles
  remain clearly labeled G7-inspired approximations.

## Android integration

The shared Kotlin engine reads recipes marked `M43|...`. Camera full-resolution
derivatives (`Lens-<captureId>-m43.jpg`), AI Gallery edits and EXIF carry this
marker. Both camera and gallery refuse to apply M43 again when the source already
carries the marker, unless the camera's explicit `force` path is requested for a
known non-M43 source. Originals are retained and never overwritten.
