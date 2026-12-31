#!/usr/bin/env python3
"""Measure Panasonic G7 RW2 -> in-camera JPEG differences.

This toolkit consumes matched RAW+JPEG pairs (same stem, .RW2 + .JPG). It
decodes the RAW side with LibRaw (through rawpy) into a display-referred sRGB
baseline, aligns each JPEG to that baseline with an ECC affine transform and
fits a linear-light 3x3 + offset transfer. The result is strictly a *measured
pairwise comparison* between LibRaw's G7 baseline and G7 JPEGs. It is:

* not a Panasonic sensor/ISP matrix,
* not a replacement for the built-in G7-inspired Photo Styles,
* not applicable to Samsung or other non-Panasonic ISP JPEGs.

The fitted profile is exported separately under calibration/out/ with explicit
provenance and residual error so measured and visually-inspired material never
get conflated. Source pairs are never modified.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

import numpy as np
from PIL import Image

SCHEMA = "luma-m43-measured-transfer-v1"


def srgb_to_linear(value: np.ndarray) -> np.ndarray:
    value = np.clip(value, 0.0, 1.0)
    return np.where(value <= 0.04045, value / 12.92, ((value + 0.055) / 1.055) ** 2.4)


def linear_to_srgb(value: np.ndarray) -> np.ndarray:
    value = np.clip(value, 0.0, None)
    return np.where(
        value <= 0.0031308,
        value * 12.92,
        1.055 * np.power(value, 1.0 / 2.4) - 0.055,
    )


def fit_linear_transfer(raw_linear: np.ndarray, target_linear: np.ndarray):
    """Fit target ~ raw @ M.T + offset in linear light."""
    features = np.hstack([raw_linear, np.ones((len(raw_linear), 1), dtype=np.float32)])
    coef, _residuals, rank, _singular = np.linalg.lstsq(features, target_linear, rcond=None)
    matrix = coef[:3].T
    offset = coef[3]
    return matrix, offset, int(rank)


def apply_linear_transfer(raw_srgb: np.ndarray, matrix: np.ndarray, offset: np.ndarray) -> np.ndarray:
    linear = srgb_to_linear(raw_srgb) @ matrix.T + offset
    return linear_to_srgb(linear)


def align_raw_to_jpeg(raw_rgb: np.ndarray, jpeg_rgb: np.ndarray):
    """Align raw RGB to JPEG RGB with an ECC affine transform at quarter scale."""
    import cv2

    h, w = jpeg_rgb.shape[:2]
    raw = cv2.resize(raw_rgb, (w, h), interpolation=cv2.INTER_AREA)
    scale = 0.25
    raw_gray = cv2.cvtColor(raw, cv2.COLOR_RGB2GRAY).astype(np.float32) / 255.0
    jpg_gray = cv2.cvtColor(jpeg_rgb, cv2.COLOR_RGB2GRAY).astype(np.float32) / 255.0
    small_raw = cv2.resize(raw_gray, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    small_jpg = cv2.resize(jpg_gray, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    warp = np.eye(2, 3, dtype=np.float32)
    criteria = (cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 80, 1e-5)
    try:
        correlation, warp = cv2.findTransformECC(small_jpg, small_raw, warp, cv2.MOTION_AFFINE, criteria, None, 5)
    except cv2.error:
        correlation = float(np.corrcoef(small_raw.ravel(), small_jpg.ravel())[0, 1])
        warp = np.eye(2, 3, dtype=np.float32)
    full = warp.copy()
    full[:, 2] /= scale
    aligned = cv2.warpAffine(
        raw,
        full,
        (w, h),
        flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
        borderMode=cv2.BORDER_REPLICATE,
    )
    return aligned, float(correlation), full.tolist()


def sample_pairs(aligned: np.ndarray, target: np.ndarray, limit: int, seed: int):
    a = aligned.astype(np.float32) / 255.0
    b = target.astype(np.float32) / 255.0
    valid = (
        (a.min(axis=2) > 0.02)
        & (a.max(axis=2) < 0.92)
        & (b.min(axis=2) > 0.02)
        & (b.max(axis=2) < 0.92)
    )
    mask = np.zeros(valid.shape, dtype=bool)
    mask[64:-64, 64:-64] = True
    ys, xs = np.nonzero(valid & mask)
    if len(xs) == 0:
        raise ValueError("No valid midtone samples")
    rng = np.random.default_rng(seed)
    count = min(limit, len(xs))
    index = rng.choice(len(xs), count, replace=False)
    return a[ys[index], xs[index]], b[ys[index], xs[index]]


def make_cube(matrix: np.ndarray, offset: np.ndarray, size: int = 33) -> str:
    if size < 2 or size > 65:
        raise ValueError("Cube size must be between 2 and 65")
    lines = [
        f'TITLE "Luma M43 measured G7 RW2-to-JPEG transfer"',
        "# Measured pairwise transfer from LibRaw G7 sRGB baseline to G7 JPEG.",
        "# Not a Panasonic RAW matrix; not for Samsung ISP inputs.",
        f"LUT_3D_SIZE {size}",
    ]
    values = np.linspace(0.0, 1.0, size, dtype=np.float32)
    grid = np.stack(np.meshgrid(values, values, values, indexing="ij"), axis=-1).reshape(-1, 3)
    out = np.clip(apply_linear_transfer(grid, matrix, offset), 0.0, 1.0)
    lines.extend(f"{r:.6f} {g:.6f} {b:.6f}" for r, g, b in out)
    return "\n".join(lines) + "\n"


def calibrate(input_dir: Path, out: Path, cube_out: Path | None, limit_per_pair: int, max_pairs: int):
    import cv2
    import rawpy

    stems = sorted(
        p.stem for p in input_dir.iterdir()
        if p.suffix.lower() == ".rw2" and (input_dir / f"{p.stem}.JPG").exists()
    )
    if max_pairs > 0:
        stems = stems[:max_pairs]
    if not stems:
        raise SystemExit(f"No paired .RW2/.JPG files found in {input_dir}")

    all_raw, all_target = [], []
    pair_reports = []
    for stem in stems:
        raw_path = input_dir / f"{stem}.RW2"
        jpg_path = input_dir / f"{stem}.JPG"
        jpeg = np.asarray(Image.open(jpg_path).convert("RGB"))
        with rawpy.imread(str(raw_path)) as raw:
            raw_rgb = raw.postprocess(
                output_bps=8,
                output_color=rawpy.ColorSpace.sRGB,
                use_camera_wb=True,
                no_auto_bright=False,
            )
        aligned, correlation, warp = align_raw_to_jpeg(raw_rgb, jpeg)
        raw_samples, target_samples = sample_pairs(aligned, jpeg, limit_per_pair, len(pair_reports) + 1)
        before = float(np.abs(raw_samples - target_samples).mean() * 255.0)
        pair_reports.append({
            "stem": stem,
            "raw_sha256": hashlib.sha256(raw_path.read_bytes()).hexdigest(),
            "jpeg_sha256": hashlib.sha256(jpg_path.read_bytes()).hexdigest(),
            "jpeg_size": [int(jpeg.shape[1]), int(jpeg.shape[0])],
            "samples": int(len(raw_samples)),
            "ecc_correlation": round(correlation, 6),
            "affine_raw_to_jpeg": [[round(v, 6) for v in row] for row in warp],
            "mean_abs_error_code_before_fit": round(before, 4),
        })
        all_raw.append(raw_samples)
        all_target.append(target_samples)
        print(f"{stem}: raw-vs-jpeg MAE {before:.2f} code values, ECC {correlation:.4f}")

    raw_srgb = np.concatenate(all_raw)
    target_srgb = np.concatenate(all_target)
    raw_linear = srgb_to_linear(raw_srgb)
    target_linear = srgb_to_linear(target_srgb)
    matrix, offset, rank = fit_linear_transfer(raw_linear, target_linear)
    prediction = apply_linear_transfer(raw_srgb, matrix, offset)
    abs_error = np.abs(prediction - target_srgb) * 255.0
    baseline_error = np.abs(raw_srgb - target_srgb) * 255.0
    fitted_mae = float(abs_error.mean())
    fitted_p95 = float(np.percentile(abs_error, 95))
    baseline_mae = float(baseline_error.mean())
    usable = fitted_mae <= 8.0 and fitted_mae < baseline_mae

    report = {
        "schema": SCHEMA,
        "profile_kind": "measured_pairwise_transfer",
        "name": "Luma M43 measured G7 RW2-to-JPEG transfer (LibRaw baseline)",
        "built_in_photo_styles_modified": False,
        "applies_to_samsung_isp": False,
        "provenance": (
            "Fitted from paired Panasonic Lumix DMC-G7 RW2/JPG frames. The RAW side is "
            "LibRaw/rawpy's G7 sRGB baseline, not raw sensor data; the target side is the "
            "G7 in-camera JPEG. This is a measured pairwise transfer, not a Panasonic RAW "
            "matrix, not a calibrated ColorChecker profile and not one of the built-in "
            "G7-inspired Photo Styles."
        ),
        "limitations": [
            "Paired scene images have residual local differences (demosaic, noise, sharpening and tone mapping) that a global linear transform cannot represent.",
            "A calibrated reflectance chart under controlled illuminants is required before claiming colorimetric G7 reproduction.",
            "Never apply these coefficients to Samsung/Android ISP JPEGs; the built-in M43 profiles remain display-referred visual approximations.",
        ],
        "alignment": "OpenCV ECC affine on quarter-resolution luminance; samples exclude clipped pixels and 64 px borders.",
        "pair_count": len(stems),
        "pairs": pair_reports,
        "input_space": {
            "transfer": "sRGB",
            "description": "LibRaw/rawpy display-referred sRGB baseline (camera WB, auto bright enabled)",
            "working_space": "linear sRGB",
        },
        "output_space": {
            "transfer": "sRGB",
            "description": "G7 in-camera JPEG rendered to sRGB 8-bit code values",
        },
        "linear_3x3_plus_offset": {
            "matrix_row_major": [[float(v) for v in row] for row in matrix],
            "offset": [float(v) for v in offset],
            "fit_rank": rank,
            "least_squares_condition_samples": int(len(raw_srgb)),
        },
        "error": {
            "baseline_mae_code": round(baseline_mae, 4),
            "fitted_mae_code": round(fitted_mae, 4),
            "fitted_p95_abs_error_code": round(fitted_p95, 4),
            "usable_for_release_profile": bool(usable),
            "acceptance_rule": "fitted_mae_code <= 8.0 and lower than LibRaw baseline",
        },
        "generated_by": "calibration/g7_calibrate.py",
    }
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(report, indent=2) + "\n")
    if cube_out is not None:
        cube_out.parent.mkdir(parents=True, exist_ok=True)
        cube_out.write_text(make_cube(matrix, offset))
    print(
        f"Wrote {out} · fitted MAE {fitted_mae:.2f} code (baseline {baseline_mae:.2f}), "
        f"release usable: {usable}"
    )


def self_test():
    rng = np.random.default_rng(7)
    raw = rng.uniform(0.05, 0.85, size=(20000, 3)).astype(np.float32)
    truth = np.array([[1.12, 0.03, -0.02], [-0.04, 0.98, 0.05], [0.01, -0.06, 1.08]], dtype=np.float32)
    bias = np.array([0.01, -0.02, 0.015], dtype=np.float32)
    target_linear = srgb_to_linear(raw) @ truth.T + bias
    target = linear_to_srgb(target_linear)
    matrix, offset, rank = fit_linear_transfer(srgb_to_linear(raw), target_linear)
    assert rank == 4, rank
    assert np.allclose(matrix, truth, atol=1e-4), (matrix, truth)
    assert np.allclose(offset, bias, atol=1e-4), offset
    identity = np.eye(3, dtype=np.float32)
    assert np.allclose(apply_linear_transfer(raw, identity, np.zeros(3, dtype=np.float32)), raw, atol=2e-3)
    cube = make_cube(matrix, offset, 5)
    assert "LUT_3D_SIZE 5" in cube and len(cube.strip().splitlines()) == 4 + 125
    print("PASS calibration self-test (fit, identity, cube)")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--input", type=Path, default=Path(__file__).resolve().parent / "data" / "g7")
    parser.add_argument("--out", type=Path, default=Path(__file__).resolve().parent / "out" / "g7-measured.json")
    parser.add_argument("--cube", type=Path, default=None)
    parser.add_argument("--samples-per-pair", type=int, default=120000)
    parser.add_argument("--max-pairs", type=int, default=0)
    args = parser.parse_args(argv)
    if args.self_test:
        self_test()
        return 0
    calibrate(args.input, args.out, args.cube, args.samples_per_pair, args.max_pairs)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
