"""Private, offline ComfyUI worker using its native SUPIRApply model patch."""

import contextlib
import functools
import math
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import uuid

import httpx
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

from . import prompts
from .install import ROOT, COMFY, SUPIR, digest

PYTHON = ROOT / "runtime/.venv/bin/python"
REVISION = "66c6fd4c0416e0db7b2d86df626ee7fb5b6b0d68"
PATCH, BASE = SUPIR.keys()
DESCRIPTOR = {
    "name": "SUPIR · v0Q",
    "scales": [1, 2, 4],
    "controls": [
        "strength",
        "guidance_scale",
        "seed",
        "steps",
        "sampler",
        "precision",
        "scale",
        "tile_size",
        "tile_overlap",
        "fidelity",
        "regions",
        "cpu_offload",
    ],
}


@functools.lru_cache(maxsize=4)
def _authentic(path, sha, mtime):
    return digest(path) == sha


def available():
    if not PYTHON.is_file() or not (COMFY / "main.py").is_file():
        return False
    import importlib.util

    if not importlib.util.find_spec("torch"):
        return False
    import torch

    if not torch.cuda.is_available():
        return False
    for name, (subdir, _, sha) in SUPIR.items():
        path = COMFY / "models" / subdir / name
        if not path.is_file() or not _authentic(path, sha, path.stat().st_mtime_ns):
            return False
    return True


def mask_for(size, region):
    w, h = size
    mask = Image.new("L", size)
    draw = ImageDraw.Draw(mask)
    for shape in region.get("shapes", []):
        tool = shape["tool"]
        points = []
        for x, y in shape["points"]:
            if not (0 <= x <= 1 and 0 <= y <= 1):
                raise ValueError("Mask coordinates must be normalized")
            points.append((round(x * (w - 1)), round(y * (h - 1))))
        if tool == "rectangle" and len(points) == 2:
            (x, y), (u, v) = points
            draw.rectangle((min(x, u), min(y, v), max(x, u), max(y, v)), fill=255)
        elif tool == "polygon" and len(points) >= 3:
            draw.polygon(points, fill=255)
        elif tool in ("brush", "eraser") and points:
            width = max(1, round(float(shape.get("width", 0.03)) * min(size)))
            if width > min(size):
                raise ValueError("Brush width exceeds image")
            fill = 0 if tool == "eraser" else 255
            draw.line(points, fill=fill, width=width, joint="curve")
            for x, y in (points[0], points[-1]):
                r = width // 2
                draw.ellipse((x - r, y - r, x + r, y + r), fill=fill)
        else:
            raise ValueError("Invalid mask tool or geometry")
    feather = float(region.get("feather", 0.005))
    if not 0 <= feather <= 0.2:
        raise ValueError("Mask feathering must be between 0 and 0.2")
    return (
        mask.filter(ImageFilter.GaussianBlur(feather * min(size))) if feather else mask
    )


def node(kind, **inputs):
    return {"class_type": kind, "inputs": inputs}


def workflow(filename, opt, seed):
    positive, negative = prompts(opt)
    tile = min(512, opt["tile_size"])
    vae = {
        "vae": ["1", 2],
        "tile_size": tile,
        "overlap": min(tile // 4, 64),
        "temporal_size": 64,
        "temporal_overlap": 8,
    }
    return {
        "1": node("CheckpointLoaderSimple", ckpt_name=BASE),
        "2": node("LoadImage", image=filename),
        "3": node("ModelPatchLoader", name=PATCH),
        "4": node(
            "SUPIRApply",
            model=["1", 0],
            model_patch=["3", 0],
            vae=["1", 2],
            image=["2", 0],
            strength_start=1.0,
            strength_end=1.0,
            restore_cfg=float(opt.get("fidelity", 4)),
            restore_cfg_s_tmin=0.05,
        ),
        "5": node("CLIPTextEncode", clip=["1", 1], text=positive),
        "6": node("CLIPTextEncode", clip=["1", 1], text=negative),
        "7": node("VAEEncodeTiled", pixels=["2", 0], **vae),
        "8": node(
            "KSampler",
            model=["4", 0],
            positive=["5", 0],
            negative=["6", 0],
            latent_image=["7", 0],
            seed=seed,
            steps=opt["steps"],
            cfg=opt["guidance_scale"],
            sampler_name=opt["sampler"],
            scheduler="karras",
            denoise=opt["strength"],
        ),
        "9": node("VAEDecodeTiled", samples=["8", 0], **vae),
        "10": node("SaveImage", images=["9", 0], filename_prefix="gallery"),
    }


@contextlib.contextmanager
def worker(opt, watch):
    import torch

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    total = torch.cuda.get_device_properties(0).total_memory / 2**30
    budget = min(
        float(opt.get("vram_budget_gib", os.getenv("GALLERY_VRAM_GIB", "9"))), total - 1
    )
    if not math.isfinite(budget) or budget < 2:
        raise ValueError("SUPIR needs at least a 2 GiB allocation budget")
    with tempfile.TemporaryDirectory(prefix="gallery-supir-") as directory:
        root = Path(directory)
        for folder in ("input", "output", "user", "temp"):
            (root / folder).mkdir()
        args = [
            str(PYTHON),
            str(COMFY / "main.py"),
            "--listen",
            "127.0.0.1",
            "--port",
            str(port),
            "--offline",
            "--disable-all-custom-nodes",
            "--disable-auto-launch",
            "--disable-metadata",
            "--disable-dynamic-vram",
            "--lowvram" if opt.get("cpu_offload", True) else "--normalvram",
            "--reserve-vram",
            str(total - budget),
            "--input-directory",
            str(root / "input"),
            "--output-directory",
            str(root / "output"),
            "--temp-directory",
            str(root / "temp"),
            "--user-directory",
            str(root / "user"),
            "--database-url",
            "sqlite:///:memory:",
            "--" + opt["precision"] + "-unet",
        ]
        with (
            (root / "worker.log").open("w+") as log,
            httpx.Client(
                base_url=f"http://127.0.0.1:{port}", timeout=15, trust_env=False
            ) as api,
        ):
            process = subprocess.Popen(
                args, cwd=COMFY, stdout=log, stderr=subprocess.STDOUT
            )
            try:
                for _ in range(240):
                    watch(process.pid)
                    if process.poll() is not None:
                        log.seek(0)
                        raise RuntimeError(
                            "SUPIR worker startup failed: " + log.read()[-1500:]
                        )
                    try:
                        if api.get("/system_stats").is_success:
                            break
                    except httpx.ConnectError:
                        pass
                    time.sleep(0.5)
                else:
                    raise TimeoutError("SUPIR worker startup timed out")
                yield root, api, process
            finally:
                process.terminate()
                try:
                    process.wait(15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def sample(source, opt, seed, root, api, proc, tick):
    filename = uuid.uuid4().hex + ".png"
    path = root / "input" / filename
    w, h = source.size
    # Align SDXL feature maps without stretching narrow or odd-sized regions.
    pad = (
        (0, max(64, math.ceil(h / 64) * 64) - h),
        (0, max(64, math.ceil(w / 64) * 64) - w),
        (0, 0),
    )
    Image.fromarray(np.pad(np.array(source), pad, mode="edge")).save(path)
    try:
        submitted = api.post("/prompt", json={"prompt": workflow(filename, opt, seed)})
        if not submitted.is_success:
            raise RuntimeError("Invalid SUPIR workflow: " + submitted.text[:1000])
        job = submitted.json()["prompt_id"]
        deadline = time.monotonic() + 3600
        while time.monotonic() < deadline:
            tick(proc.pid)
            if proc.poll() is not None:
                raise RuntimeError("SUPIR worker stopped during inference")
            entry = api.get("/history/" + job).raise_for_status().json().get(job)
            if entry:
                if entry["status"]["status_str"] != "success":
                    errors = [
                        m[1].get("exception_message", m[0])
                        for m in entry["status"]["messages"]
                        if m[0] == "execution_error"
                    ]
                    raise RuntimeError("SUPIR: " + " ".join(errors)[:800])
                result = entry["outputs"]["10"]["images"][0]
                out = root / "output" / result["subfolder"] / result["filename"]
                try:
                    with Image.open(out) as rendered:
                        return rendered.convert("RGB").crop((0, 0, w, h))
                finally:
                    out.unlink(missing_ok=True)
            time.sleep(0.3)
        raise TimeoutError("SUPIR job exceeded one hour")
    finally:
        path.unlink(missing_ok=True)


def restore(image, opt, progress):
    if not available():
        raise RuntimeError("Install the local SUPIR runtime and verified weights first")
    opt = dict(opt)
    seed = opt.get("seed")
    opt["seed"] = secrets.randbits(52) if seed is None else int(seed)
    quality = opt.get("quality", "balanced").lower()
    opt["steps"] = int(
        opt.get(
            "steps",
            {"fast": 12, "balanced": 24, "maximum quality": 40}.get(quality, 24),
        )
    )
    opt["guidance_scale"] = float(opt.get("guidance_scale", 5.0))
    opt["strength"] = float(opt.get("strength", opt.get("restoration_strength", 0.65)))
    opt["precision"] = opt.get("precision", "fp16")
    if opt["precision"] == "auto":
        opt["precision"] = "fp16"
    opt["sampler"] = opt.get("sampler", "dpmpp_2m")
    tile = int(opt.get("tile_size", 768))
    overlap = int(opt.get("tile_overlap", 64))
    scale = int(opt.get("scale", 1))
    if (
        not 0 <= opt["seed"] < 2**63
        or not 1 <= opt["steps"] <= 100
        or not 0 <= opt["strength"] <= 1
        or not 0 <= opt["guidance_scale"] <= 20
        or not 0 <= float(opt.get("fidelity", 4)) <= 20
        or opt["sampler"] not in ("euler", "dpmpp_2m")
        or opt["precision"] not in ("fp16", "bf16", "fp8_e4m3fn")
        or scale not in (1, 2, 4)
        or tile % 64
        or not 128 <= tile <= 1536
        or not 0 <= overlap <= tile // 2
    ):
        raise ValueError("Invalid SUPIR sampler or tile parameters")
    size = (image.width * scale, image.height * scale)
    if math.prod(size) > 128_000_000:
        raise ValueError("SUPIR output exceeds 128 megapixels")
    base = image.resize(size, Image.Resampling.LANCZOS) if scale != 1 else image
    result = base.copy()
    regions = opt.get("regions") or [None]
    stage = [0.0, "Starting SUPIR"]
    peak = None
    try:
        import pynvml
    except ImportError:
        pynvml = None
    gpu = None
    if pynvml is not None:
        try:
            pynvml.nvmlInit()
            gpu = pynvml.nvmlDeviceGetHandleByIndex(0)
        except pynvml.NVMLError:
            pass

    def watch(pid):
        nonlocal peak
        progress(*stage)
        if gpu is not None:
            try:
                for p in pynvml.nvmlDeviceGetComputeRunningProcesses(gpu):
                    if p.pid == pid and p.usedGpuMemory is not None:
                        peak = max(peak or 0, p.usedGpuMemory)
            except pynvml.NVMLError:
                pass

    started = time.monotonic()
    try:
        while True:
            opt["tile_size"] = tile
            try:
                with worker(opt, watch) as (root, api, proc):
                    for i, region in enumerate(regions):
                        local = {
                            **opt,
                            **(
                                {
                                    k: region[k]
                                    for k in ("context", "text_hint")
                                    if k in region
                                }
                                if region
                                else {}
                            ),
                        }
                        mask = mask_for(size, region) if region else None
                        box = mask.getbbox() if mask else (0, 0, *size)
                        if not box:
                            raise ValueError("Selected region is empty")
                        l, t, r, b = box
                        count = math.ceil((r - l) / tile) * math.ceil((b - t) / tile)
                        n = 0
                        for y in range(t, b, tile):
                            for x in range(l, r, tile):
                                stage[:] = [
                                    (i + n / count) / len(regions),
                                    f"SUPIR · region {i + 1}/{len(regions)} · tile {n + 1}/{count}",
                                ]
                                ex, ey = min(x + tile, r), min(y + tile, b)
                                left, top = max(0, x - overlap), max(0, y - overlap)
                                padded = (
                                    left,
                                    top,
                                    min(size[0], ex + overlap),
                                    min(size[1], ey + overlap),
                                )
                                tile_mask = mask.crop((x, y, ex, ey)) if mask else None
                                if tile_mask is None or tile_mask.getbbox():
                                    output = sample(
                                        base.crop(padded),
                                        local,
                                        opt["seed"],
                                        root,
                                        api,
                                        proc,
                                        watch,
                                    )
                                    core = output.crop(
                                        (x - left, y - top, ex - left, ey - top)
                                    )
                                    result.paste(core, (x, y), tile_mask)
                                n += 1
                break
            except RuntimeError as err:
                if "out of memory" not in str(err).lower() or tile <= 128:
                    raise
                tile = max(128, (tile // 128) * 64)
                overlap = min(tile // 2, overlap)
                result = base.copy()
                stage[:] = [0, "Retrying with smaller tiles"]
    finally:
        if gpu is not None:
            pynvml.nvmlShutdown()
    pos, neg = prompts(opt)
    progress(1, "Restored")
    return result, dict(
        model="SUPIR",
        model_variant=PATCH,
        model_version=SUPIR[PATCH][2],
        backend_revision=REVISION,
        base_model=BASE,
        seed=opt["seed"],
        precision=opt["precision"],
        sampler=opt["sampler"],
        steps=opt["steps"],
        guidance_scale=opt["guidance_scale"],
        restoration_strength=opt["strength"],
        fidelity=opt.get("fidelity", 4),
        tile_size=tile,
        tile_overlap=overlap,
        scale=scale,
        positive_prompt=pos,
        negative_prompt=neg,
        regions=[
            {**r, "positive_prompt": prompts({**opt, **r})[0]} for r in regions if r
        ],
        generative=True,
        processing_seconds=time.monotonic() - started,
        peak_vram_bytes=peak,
        peak_vram_method="sampled NVML worker-process allocation",
    )
