# Luma M43 — status, integration and limitations

Luma M43 is a shared, pure-Kotlin photographic profile family inspired by the
Panasonic Lumix DMC-G7 Photo Styles. It is compiled into both Luma Camera
(`android/`) and Luma Gallery (`ai-gallery/`) from
`shared/m43/src/luma/m43/`; the same recipe model drives the CPU renderer, the
GLES preview shader, generated 3D LUTs and the gallery editor.

## Status

- **Engine:** `M43Types.kt`, `M43Engine.kt`, `M43ColorMath.kt`,
  `M43Lut.kt` and `M43PreviewShader.kt` implement eight styles (Standard,
  Natural, Vivid, Scenery, Portrait, Monochrome, Cinelike D, Cinelike V),
  strength control, per-style adjustments and optional `.cube` LUTs.
- **Camera integration:** the camera viewfinder applies M43 through the GLES
  preview path; full-resolution stills are developed to a separate
  `Lens-<captureId>-m43.jpg` derivative while retaining the original JPEG.
  M43 recipes are persisted in app preferences and recorded in EXIF.
- **Gallery integration:** **Edit → M43** exposes the same styles, strength and
  adjustments. M43 renders in place before ordinary editor grading, saves a
  new file, and writes `M43|...` metadata via `M43Edit.kt`.
- **Double-application guard:** any source whose `ImageDescription`,
  `UserComment` or `Software` already carries an `M43|...` marker is refused
  for further M43 development. The gallery exposes ordinary edits on such a
  derivative but keeps M43 disabled; the camera blocks silent re-application
  unless an explicit force path is requested for a known non-M43 source.
- **Host coverage:** `tests/m43/run.sh` runs the M43 engine assertions (profile
  round-trip, zero-strength identity, neutral monotonicity, LUT round-trip),
  flash-interlock tests and the gallery marker/guard assertions.

## Inspired profiles vs measured analysis

The built-in styles are **visually inspired approximations** derived from
public G7 manual/Photo Style descriptions. They are **not** measured Panasonic
sensor matrices, are not a colorimetric reproduction of the G7, and carry an
explicit provenance string in every recipe. Do not present them as a
calibrated G7 profile.

`calibration/g7_calibrate.py` is kept separate for measured RW2/JPEG pairwise
analysis. It fits a global linear-light transfer from LibRaw's G7 baseline to
Panasonic's G7 JPEG rendering on a local, ignored corpus. Current corpus fit
fails the release acceptance rule (`fitted_mae_code` worse than the baseline),
so `calibration/out/g7-measured.json` records
`usable_for_release_profile: false`. Until controlled reflectance-chart data
and passing acceptance exist, no fitted profile is shipped and the toolkit
output must not be presented as a G7 calibration.

## Constraints preserved

- Inputs are **display-referred ISP outputs** (sRGB JPEG/YUV-derived images),
  never a RAW mosaic. The tested SM-A556B exposes no `RAW_SENSOR` stream;
  Panasonic RAW matrices are therefore never applied to Samsung data.
- M43 processing transforms packed sRGB pixels once. Gallery and camera paths
  force `M43InputSpace.SRGB_ISP` and do not reinterpret Android's backing color
  space or apply a second transfer curve.
- Originals are retained and never overwritten. Derived files are separate
  MediaStore entries with copied capture metadata plus M43 provenance.
- Gallery M43 uses the shared engine from `shared/m43/src` and records its
  marker in EXIF so another pass is blocked.

## Limitations

- Built-in profiles are artistic approximations; they are not measured G7
  color, and fitted measured profiles are not release-ready.
- The M43 pipeline produces 8-bit SDR JPEG output; it does not provide 10-bit
  HDR, RAW development, or highlight recovery beyond the source JPEG.
- Full-resolution M43 rendering is memory- and CPU-bound on large photos; the
  gallery preview uses downscaled frames and full exports are bounded by
  available memory.
- Monochrome and Cinelike styles are look emulations, not camera-mode
  emulation; video recording does not apply M43 in the encoder path.
- No physical flash/torch test has been performed. The flash/torch safety
  interlock remains fail-closed and automated-test-locked by default; manual
  torch stays on until the user turns it off, with no cooldown or timer.
