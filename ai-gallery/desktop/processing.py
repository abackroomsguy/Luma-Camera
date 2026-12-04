"""Still image restoration and provenance for standalone gallery jobs."""

import hashlib
import io
import json
import datetime as dt
import time
from pathlib import Path
import cv2
import numpy as np
from PIL import Image, ImageCms, ImageOps
from models import restore, prompts
from shared_luma import CAMERA_DESKTOP, shared_module


def thumbnail(img, limit=832):
    h, w = img.shape[:2]
    scale = min(1.0, limit / max(h, w))
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    return cv2.resize(
        gray,
        (max(1, round(w * scale)), max(1, round(h * scale))),
        interpolation=cv2.INTER_AREA,
    ).astype(np.float32)


RAW_EXTENSIONS = {
    ".dng",
    ".cr2",
    ".cr3",
    ".nef",
    ".arw",
    ".raf",
    ".rw2",
    ".orf",
    ".srw",
}


def read_raw(path):
    import rawpy

    with rawpy.imread(str(path)) as raw:
        dims = raw.sizes
        if dims.width * dims.height > 64_000_000:
            raise ValueError("RAW exceeds the 64 megapixel processing limit")
        rgb = raw.postprocess(
            use_camera_wb=True, output_color=rawpy.ColorSpace.sRGB, output_bps=8
        )
        return Image.fromarray(rgb)


def read(path, filename=""):
    from PIL import UnidentifiedImageError
    import pillow_heif

    pillow_heif.register_heif_opener()
    if Path(filename).suffix.lower() in RAW_EXTENSIONS:
        return read_raw(path)
    try:
        src = Image.open(path)
    except UnidentifiedImageError:
        return read_raw(path)
    with src:
        if src.width * src.height > 64_000_000:
            raise ValueError("Input exceeds the 64 megapixel processing limit")
        if src.format == "TIFF" and 50706 in getattr(src, "tag_v2", {}):
            return read_raw(path)
        image = ImageOps.exif_transpose(src)
        profile = src.info.get("icc_profile")
        if profile:
            image = ImageCms.profileToProfile(
                image,
                ImageCms.ImageCmsProfile(io.BytesIO(profile)),
                ImageCms.createProfile("sRGB"),
                outputMode="RGB",
            )
        return image.convert("RGB")


def fuse(paths, scale, mark, names):
    if not 2 <= len(paths) <= 12:
        raise ValueError("Select 2–12 frames")
    if scale not in (1, 2):
        raise ValueError("Fusion supports 1× and 2×")
    scores = []
    size = None
    for i, p in enumerate(paths):
        img = read(p, names[i])
        if size and size != img.size:
            raise ValueError("Frame dimensions differ")
        size = img.size
        scores.append(
            cv2.Laplacian(thumbnail(np.asarray(img)[:, :, ::-1]), cv2.CV_32F).var()
        )
    if size[0] * size[1] * scale**2 > 52_000_000:
        raise ValueError("Choose a smaller fusion scale")
    best = int(np.argmax(scores))
    ref = np.asarray(read(paths[best], names[best]))
    gray = thumbnail(ref[:, :, ::-1])
    win = cv2.createHanningWindow(gray.shape[::-1], cv2.CV_32F)
    outsize = (size[0] * scale, size[1] * scale)
    target = cv2.resize(ref, outsize, interpolation=cv2.INTER_CUBIC)
    total = target.astype(np.float32)
    weights = np.ones(target.shape[:2], np.float32)
    used = [best]
    for i, p in enumerate(paths):
        mark(i / len(paths), "Aligning frames")
        if i == best or scores[i] < scores[best] * 0.45:
            continue
        rgb = np.asarray(read(p, names[i]))
        (x, y), confidence = cv2.phaseCorrelate(
            gray.copy(), thumbnail(rgb[:, :, ::-1]), win
        )
        if (
            confidence < 0.12
            or not np.isfinite(x + y)
            or abs(x) > gray.shape[1] * 0.15
            or abs(y) > gray.shape[0] * 0.15
        ):
            continue
        matrix = np.float32(
            [
                [scale, 0, (scale - 1) / 2 - x * size[0] * scale / gray.shape[1]],
                [0, scale, (scale - 1) / 2 - y * size[1] * scale / gray.shape[0]],
            ]
        )
        aligned = cv2.warpAffine(rgb, matrix, outsize, flags=cv2.INTER_CUBIC)
        weight = (
            np.maximum(
                0,
                1
                - cv2.cvtColor(cv2.absdiff(target, aligned), cv2.COLOR_RGB2GRAY).astype(
                    np.float32
                )
                / 26,
            )
            ** 2
        )
        if weight.mean() < 0.15:
            continue
        total += aligned * weight[:, :, None]
        weights += weight
        used.append(i)
    total /= weights[:, :, None]
    return Image.fromarray(total.clip(0, 255).astype(np.uint8)), dict(
        reference_frame=best, accepted_frames=used
    )


def process(folder, options, mark):
    inputs = sorted(folder.glob("source-*.bin"))
    start = time.monotonic()

    def filehash(path):
        with path.open("rb") as f:
            return hashlib.file_digest(f, "sha256").hexdigest()

    hashes = [filehash(p) for p in inputs]
    if options.get("_hashes") and hashes != options["_hashes"]:
        raise ValueError(
            "Source changed during upload. Select the original and queue again."
        )
    names = options.get("source_names") or [""] * len(inputs)
    if len(names) != len(inputs):
        raise ValueError("Source names and image count differ")
    rgb = read(inputs[0], names[0])
    mode = options["model"]
    meta = {}
    mark(0, "Preparing photograph")
    if mode == "opencv":
        data = np.asarray(rgb)
        clean = cv2.bilateralFilter(data, 5, 16, 3)
        mixed = cv2.addWeighted(data, 0.65, clean, 0.35, 0)
        observed = np.maximum(1, mixed.astype(np.float32))
        estimate = observed.copy()
        for _ in range(2):
            ratio = observed / np.maximum(1, cv2.GaussianBlur(estimate, (5, 5), 0.8))
            estimate *= cv2.GaussianBlur(ratio, (5, 5), 0.8)
        deblurred = cv2.addWeighted(
            mixed, 0.65, np.clip(estimate, 0, 255).astype(np.uint8), 0.35, 0
        )
        output = Image.fromarray(
            cv2.addWeighted(
                deblurred, 1.15, cv2.GaussianBlur(deblurred, (0, 0), 0.9), -0.15, 0
            )
        )
    elif mode == "fusion":
        output, meta = fuse(inputs, int(options.get("scale", 1)), mark, names)
    elif mode == "signature":
        signature = shared_module("signature")
        if signature is None:
            raise ValueError("Install the shared Luma Signature processor")
        graded, meta = signature.grade(
            cv2.cvtColor(np.asarray(rgb), cv2.COLOR_RGB2BGR),
            style=options.get("style", "signature"),
            strength=options.get("strength", 65),
            mark=lambda percent, message: mark(.05 + .9 * percent / 100, message),
            models=CAMERA_DESKTOP / "models",
        )
        output = Image.fromarray(cv2.cvtColor(graded, cv2.COLOR_BGR2RGB))
    else:
        output, meta = restore(mode, rgb, options, mark)
    if mode == "realesrgan":
        strength = float(options.get("restoration_strength", 1))
        if not 0 <= strength <= 1:
            raise ValueError("Restoration strength must be between zero and one")
        if strength < 1:
            output = Image.blend(
                rgb.resize(output.size, Image.Resampling.LANCZOS), output, strength
            )
    mark(0.97, "Writing derivative")
    reference = inputs[meta.get("reference_frame", 0)]
    copied = Image.Exif()
    try:
        with Image.open(reference) as orig:
            exif = orig.getexif()
        for key in [271, 272, 315, 33432, 306]:
            if key in exif:
                copied[key] = exif[key]
        sub = exif.get_ifd(34665)
        if sub:
            copied[34665] = {
                k: sub[k]
                for k in (36867, 36868, 33434, 33437, 34855, 37386, 42036)
                if k in sub
            }
    except (OSError, ValueError, SyntaxError):
        pass
    copied[305] = "Luma Gallery"
    if mode == "signature":
        copied[270] = f"Luma non-destructive development ({options.get('style', 'signature')})"
    else:
        copied[270] = "AI-reconstructed photograph" if meta.get("generative") else "Restored photograph"
    output.save(
        folder / "result.png",
        "PNG",
        compress_level=3,
        exif=copied,
        icc_profile=ImageCms.ImageCmsProfile(ImageCms.createProfile("sRGB")).tobytes(),
    )
    positive, negative = prompts(options) if mode == "supir" else (None, None)
    report = {
        **{k: v for k, v in options.items() if not k.startswith("_")},
        "model_version": cv2.__version__,
        "peak_vram_bytes": None,
        **meta,
        "original_hash": hashes[0],
        "input_hashes": hashes,
        "original_resolution": rgb.size,
        "output_resolution": output.size,
        "positive_prompt": positive,
        "negative_prompt": negative,
        "processing_seconds": time.monotonic() - start,
        "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
    }
    (folder / "result.json").write_text(json.dumps(report, indent=2))
    rgb.thumbnail((480, 480))
    rgb.save(folder / "before.jpg", quality=82)
    output.thumbnail((480, 480))
    output.save(folder / "after.jpg", quality=82)
