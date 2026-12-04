"""Local neural model interface. All images are upright RGB Pillow images."""

from functools import lru_cache
import gc
import importlib.util
import math
import os
import threading
import time

from .install import CHECKPOINTS, WEIGHTS, digest

NAMES = {
    ("realesrgan", 2): "RealESRGAN_x2plus.pth",
    ("realesrgan", 4): "RealESRGAN_x4plus.pth",
    ("swinir", 2): "002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth",
    ("swinir-denoise", 1): "005_colorDN_DFWB_s128w8_SwinIR-M_noise15.pth",
}
NEGATIVE = (
    "blurry, out of focus, illegible text, morphed letters, distorted typography, "
    "garbled text, extra characters, watercolor, oil painting, CGI, 3D render, "
    "over-sharpened, haloing, artifacts, noise"
)
LOCK = threading.RLock()
_cached = None


def prompts(options):
    context = (options.get("context") or "").strip()
    hint = (options.get("text_hint") or "").strip()
    fields = [
        "high-resolution photograph",
        "sharp focus",
        "crisp edges",
        "natural lighting",
        "realistic textures",
    ]
    if context:
        fields.append(context)
    if hint:
        fields.append(f'text reading "{hint}"')
    fields.extend(["photorealistic", "accurate lettering"])
    return options.get("positive_prompt") or ", ".join(fields), options.get(
        "negative_prompt", NEGATIVE
    )


@lru_cache(maxsize=12)
def _verified(path, size, modified, ctime):
    return digest(path) == CHECKPOINTS[path.name][1]


def capabilities():
    found = {}
    if importlib.util.find_spec("torch") and importlib.util.find_spec("spandrel"):
        import torch

        if torch.cuda.is_available():
            for (name, scale), filename in NAMES.items():
                target = WEIGHTS / filename
                if target.is_file():
                    st = target.stat()
                    if _verified(target, st.st_size, st.st_mtime_ns, st.st_ctime_ns):
                        info = found.setdefault(
                            name,
                            {
                                "name": {
                                    "realesrgan": "Real-ESRGAN",
                                    "swinir": "SwinIR Super Resolution",
                                    "swinir-denoise": "SwinIR Color Denoising",
                                }[name],
                                "scales": [],
                                "controls": [
                                    "scale",
                                    "precision",
                                    "tile_size",
                                    "tile_overlap",
                                ],
                            },
                        )
                        info["scales"].append(scale)
                        info["precisions"] = ["auto", "fp32"] + (
                            ["fp16"] if name == "realesrgan" else []
                        )
    from . import supir

    if supir.available():
        import torch

        precisions = ["fp16"]
        if torch.cuda.is_bf16_supported():
            precisions.append("bf16")
        if (
            torch.cuda.get_device_capability() == (12, 0)
            and "5070" in torch.cuda.get_device_name()
        ):
            precisions.append("fp8_e4m3fn")
        found["supir"] = {**supir.DESCRIPTOR, "precisions": precisions}
    return found


def _release():
    global _cached
    import torch

    _cached = None
    gc.collect()
    torch.cuda.empty_cache()


def _tiles(model, image, tile, overlap, progress):
    import numpy as np
    import torch
    from PIL import Image

    w, h = image.size
    scale = model.scale
    result = Image.new("RGB", (w * scale, h * scale))
    count = ((w + tile - 1) // tile) * ((h + tile - 1) // tile)
    n = 0
    with torch.inference_mode():
        for y in range(0, h, tile):
            for x in range(0, w, tile):
                progress(n / count, "Restoring tiles")
                right, bottom = min(x + tile, w), min(y + tile, h)
                left, top = max(x - overlap, 0), max(y - overlap, 0)
                region = image.crop(
                    (left, top, min(w, right + overlap), min(h, bottom + overlap))
                )
                inp = (
                    torch.from_numpy(np.array(region))
                    .permute(2, 0, 1)[None]
                    .to(device="cuda", dtype=model.dtype)
                    .div_(255)
                )
                out = (
                    model(inp)[0]
                    .clamp_(0, 1)
                    .mul_(255)
                    .round_()
                    .byte()
                    .permute(1, 2, 0)
                    .cpu()
                    .numpy()
                )
                core = out[
                    (y - top) * scale : (bottom - top) * scale,
                    (x - left) * scale : (right - left) * scale,
                ]
                result.paste(Image.fromarray(core), (x * scale, y * scale))
                n += 1
    return result


def restore(model_id, rgb_image, options, progress=lambda fraction, stage: None):
    global _cached
    from PIL import Image

    image = rgb_image.convert("RGB") if rgb_image.mode != "RGB" else rgb_image
    with LOCK:
        if model_id == "supir":
            if _cached is not None:
                _release()
            from . import supir

            return supir.restore(image, options, progress)
        import torch
        from spandrel import ModelLoader

        start = time.monotonic()
        scale = int(options.get("scale", 1 if model_id == "swinir-denoise" else 2))
        if (model_id, scale) not in NAMES:
            raise ValueError("Unsupported model or native scale")
        if image.width * image.height * scale * scale > 256_000_000:
            raise ValueError("Output exceeds 256 megapixels")
        filename = NAMES[model_id, scale]
        path = WEIGHTS / filename
        st = path.stat()
        if not _verified(path, st.st_size, st.st_mtime_ns, st.st_ctime_ns):
            raise ValueError("Checkpoint verification failed")
        if not torch.cuda.is_available():
            raise RuntimeError("CUDA is unavailable")
        torch.cuda.synchronize()
        torch.cuda.reset_peak_memory_stats()
        precision = str(options.get("precision", "auto"))
        if precision not in ("auto", "fp16", "fp32"):
            raise ValueError("Expected auto, fp16 or fp32 precision")
        tile = int(options.get("tile_size", 192))
        overlap = int(options.get("tile_overlap", 24))
        if not 32 <= tile <= 1024 or not 0 <= overlap <= min(tile // 2, 128):
            raise ValueError("Invalid tile geometry")
        key = (filename, precision)
        total = torch.cuda.get_device_properties(0).total_memory
        budget = min(
            float(options.get("vram_budget_gib", os.getenv("GALLERY_VRAM_GIB", "9")))
            * 2**30,
            total - 2**30,
        )
        if not math.isfinite(budget) or budget < 2**30:
            raise ValueError("VRAM budget must allow at least one GiB")
        torch.cuda.set_per_process_memory_fraction(budget / total)
        try:
            if _cached is None or _cached[0] != key:
                _release()
                progress(0, "Loading weights")
                model = ModelLoader().load_from_file(str(path)).eval().to("cuda")
                if precision == "fp16" and not model.supports_half:
                    raise ValueError("This checkpoint requires FP32")
                if precision != "fp32" and model.supports_half:
                    model = model.half()
                _cached = (key, model)
            model = _cached[1]
            while True:
                try:
                    output = _tiles(
                        model, image, tile, min(overlap, tile // 2), progress
                    )
                    break
                except torch.cuda.OutOfMemoryError:
                    if tile <= 32:
                        raise
                gc.collect()
                torch.cuda.empty_cache()
                tile = max(32, tile // 2)
            torch.cuda.synchronize()
            metadata = dict(
                model=model_id,
                model_variant=filename,
                model_version=CHECKPOINTS[filename][1],
                precision=str(model.dtype),
                scale=scale,
                tile_size=tile,
                tile_overlap=min(overlap, tile // 2),
                vram_budget_gib=budget / 2**30,
                peak_vram_bytes=torch.cuda.max_memory_reserved(),
                processing_seconds=time.monotonic() - start,
                generative=model_id == "realesrgan",
                peak_vram_method="PyTorch allocator peak reserved bytes",
                model_runtime="spandrel",
                pytorch_version=str(torch.__version__),
            )
            progress(1, "Restored")
            return output, metadata
        finally:
            if not options.get("cache_model", False):
                model = None
                _release()
