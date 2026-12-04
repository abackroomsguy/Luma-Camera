"""Desktop image restoration. OpenCV works in BGR; Spandrel expects RGB."""
import gc
import math
import logging
import time
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageOps

MODELS = {
    "swinir": "002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth",
    "realesrgan": "RealESRGAN_x2plus.pth",
}
MAX_PIXELS = 52_000_000


def load_crop(source, crop):
    with Image.open(source) as image:
        if image.format != "JPEG" or image.width * image.height > MAX_PIXELS:
            raise ValueError("Expected a JPEG of at most 52 megapixels")
        upright = ImageOps.exif_transpose(image)
        w, h = upright.size
        cw, ch = max(1, round(w / crop)), max(1, round(h / crop))
        x, y = (w - cw) // 2, (h - ch) // 2
        roi = upright.crop((x, y, x + cw, y + ch)).convert("RGB")
        return cv2.cvtColor(np.asarray(roi), cv2.COLOR_RGB2BGR), (w, h)


def thumbnail(img, limit=832):
    h, w = img.shape[:2]
    scale = min(1.0, limit / max(h, w))
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    return cv2.resize(gray, (max(1, round(w*scale)), max(1, round(h*scale))),
                      interpolation=cv2.INTER_AREA).astype(np.float32)


def fuse(paths, crop, mark, enable=True):
    """Align most focused exposure first and gate occluded/moving pixels."""
    base, size = load_crop(paths[0], crop)
    if not enable or len(paths) == 1:
        return base, size, 1, 1
    scores = []
    for i, path in enumerate(paths):
        mark(2 + 8*i/len(paths), "Measuring focus")
        frame, dims = load_crop(path, crop)
        if dims != size:
            raise ValueError("Burst frames must have the same upright dimensions")
        score = cv2.Laplacian(thumbnail(frame), cv2.CV_32F).var()
        scores.append(float(score))
    del frame
    best = int(np.argmax(scores))
    base, _ = load_crop(paths[best], crop)
    ref = thumbnail(base)
    if min(ref.shape) < 8:
        return base, size, 1, 1
    window = cv2.createHanningWindow((ref.shape[1], ref.shape[0]), cv2.CV_32F)
    h, w = base.shape[:2]
    # Accumulate shifted source samples on a finer grid where memory permits.
    # Reference-only regions retain the sharp reference in moving subjects.
    scale = 2 if crop >= 2 and w*h <= 4_000_000 else 1
    out_size = (w*scale, h*scale)
    reference = cv2.resize(base, out_size, interpolation=cv2.INTER_CUBIC)
    total = reference.astype(np.float32)
    weights = np.ones(reference.shape[:2], np.float32)
    accepted = 1
    for i, path in enumerate(paths):
        mark(11 + 20*i/len(paths), "Aligning burst")
        if i == best or scores[i] < scores[best] * 0.45:
            continue
        frame, _ = load_crop(path, crop)
        (dx, dy), confidence = cv2.phaseCorrelate(ref.copy(), thumbnail(frame), window)
        dx *= w/ref.shape[1]
        dy *= h/ref.shape[0]
        if confidence < 0.12 or not math.isfinite(dx+dy) or abs(dx)>w*.15 or abs(dy)>h*.15:
            continue
        mat = np.float32([[scale, 0, (scale-1)/2 - dx*scale],
                          [0, scale, (scale-1)/2 - dy*scale]])
        aligned = cv2.warpAffine(frame, mat, out_size, flags=cv2.INTER_CUBIC,
                                 borderMode=cv2.BORDER_REPLICATE)
        # Limit the contribution when moving foliage, wings or parallax change the scene.
        diff = cv2.cvtColor(cv2.absdiff(reference, aligned), cv2.COLOR_BGR2GRAY)
        weight = np.clip(1 - diff.astype(np.float32)/26, 0, 1)**2
        if dx:
            edge = min(out_size[0], math.ceil(abs(dx)*scale)+2)
            if dx>0:
                weight[:, -edge:] = 0
            else:
                weight[:, :edge] = 0
        if dy:
            edge = min(out_size[1], math.ceil(abs(dy)*scale)+2)
            if dy>0:
                weight[-edge:] = 0
            else:
                weight[:edge] = 0
        if np.mean(weight) < .15:
            continue
        total += aligned * weight[:, :, None]
        weights += weight
        accepted += 1
    np.divide(total, weights[:, :, None], out=total)
    return np.clip(total, 0, 255).astype(np.uint8), size, accepted, scale


class Restorer:
    """One resident model; stills and preview serialize access in the service."""
    def __init__(self, models):
        self.models = Path(models)
        self.model = None
        self.name = None

    def load(self, name):
        import torch
        from spandrel import ModelLoader
        if self.name == name and self.model is not None:
            return self.model
        if not torch.cuda.is_available():
            raise RuntimeError("CUDA is unavailable. Check GPU driver and PyTorch installation.")
        path = self.models / MODELS[name]
        if not path.is_file():
            raise RuntimeError(f"Missing {path.name}. Run desktop/download-models.py.")
        self.model = None
        self.name = None
        gc.collect()
        torch.cuda.empty_cache()
        if name == "realesrgan" and any(self.models.glob("rrdb-x2-*.engine")):
            try:
                from tensorrt_rrdb import TensorRTRestorer, engine_path
                engine = engine_path(self.models)
                if engine.is_file():
                    self.model = TensorRTRestorer(engine)
                    self.name = name
                    return self.model
            except (ImportError,RuntimeError,OSError) as exc:
                logging.getLogger(__name__).warning("Using PyTorch after TensorRT load failed: %s", exc)
        model = ModelLoader().load_from_file(str(path)).eval().to("cuda")
        self.model = model.half() if model.supports_half else model
        self.name = name
        return self.model

    def neural(self, src, name, mark, target_size=None):
        import torch
        model = self.load(name)
        h, w = src.shape[:2]
        native_scale = model.scale
        # A full sensor frame already fills the output. Avoid a 200 MP staging buffer.
        ow, oh = target_size or (w * native_scale, h * native_scale)
        ow, oh = min(ow, w * native_scale), min(oh, h * native_scale)
        result = np.empty((oh, ow, 3), np.uint8)
        tile = 192
        while tile >= 32:
            try:
                with torch.inference_mode():
                    for y in range(0, h, tile):
                        for x in range(0, w, tile):
                            mark(35+56*(y*w + min(tile, h-y)*x)/(w*h), f"CUDA {name}")
                            xe, ye = min(w,x+tile), min(h,y+tile)
                            x0,y0 = max(x-24,0), max(y-24,0)
                            patch = src[y0:min(ye+24,h), x0:min(xe+24,w)]
                            rgb = cv2.cvtColor(patch, cv2.COLOR_BGR2RGB)
                            data = torch.from_numpy(rgb).permute(2,0,1).unsqueeze(0).to(
                                device="cuda", dtype=model.dtype).div_(255)
                            pred = model(data).clamp_(0,1).mul_(255).round_().to(torch.uint8)
                            arr = pred[0].permute(1,2,0).cpu().numpy()
                            t = native_scale
                            core = arr[(y-y0)*t:(ye-y0)*t, (x-x0)*t:(xe-x0)*t]
                            ox, oy = round(x*ow/w), round(y*oh/h)
                            ex, ey = round(xe*ow/w), round(ye*oh/h)
                            if ex>ox and ey>oy:
                                result[oy:ey,ox:ex] = cv2.resize(core,(ex-ox,ey-oy),
                                    interpolation=cv2.INTER_AREA)[:,:,::-1]
                return result
            except torch.cuda.OutOfMemoryError:
                tile //= 2
            # Clear references after the exception traceback has gone out of scope.
            data = pred = None
            gc.collect()
            torch.cuda.empty_cache()
        raise RuntimeError("Insufficient GPU memory even with 32-pixel tiles")

    def process(self, paths, output, mode, crop, model_name, mark, deconvolve=False, color=False):
        start = time.monotonic()
        src, size, accepted, fusion_scale = fuse(paths, crop, mark, enable=mode!="OFF")
        chosen = None
        if mode != "OFF":
            chosen = ("swinir" if mode == "NATURAL" else "realesrgan") if model_name == "auto" else model_name
            if mode == "NATURAL" and chosen == "realesrgan":
                raise ValueError("Choose EXTREME to enable GAN restoration")
            mark(33, "Denoising")
            # Edge-preserving filter, followed by optional bounded inverse-blur iteration.
            src = cv2.addWeighted(src, .70, cv2.bilateralFilter(src, 5, 14, 3), .30, 0)
            if deconvolve:
                obs = np.maximum(1., src.astype(np.float32))
                est = obs.copy()
                for _ in range(2):
                    ratio = obs / np.maximum(1., cv2.GaussianBlur(est,(5,5),.85))
                    est *= cv2.GaussianBlur(ratio,(5,5),.85)
                src = np.clip(est,0,255).astype(np.uint8)
            restored = self.neural(src, chosen, mark, size)
            original = cv2.resize(src,(restored.shape[1],restored.shape[0]),interpolation=cv2.INTER_CUBIC)
            factor = .32 if mode == "NATURAL" else .85
            src = cv2.addWeighted(original, 1-factor, restored, factor, 0)
            src = cv2.addWeighted(src, 1.15, cv2.GaussianBlur(src,(0,0),.9), -.15, 0)
            if color:
                mean = np.array(cv2.mean(src)[:3])
                gain = np.clip(mean.mean()/np.maximum(mean, 1), .92, 1.08)
                src = cv2.transform(src, np.diag(gain).astype(np.float32))
        mark(94, "Encoding")
        final = cv2.resize(src, size, interpolation=cv2.INTER_CUBIC)
        metadata = {"mode": mode, "model": chosen, "generative": chosen == "realesrgan",
                    "backend": ("opencv" if chosen is None else getattr(self.model, "backend", "pytorch")),
                    "digital_crop":crop, "frames_received":len(paths),"frames_fused":accepted,
                    "fusion_grid":fusion_scale,"width":size[0],"height":size[1]}
        import json
        exif = Image.Exif()
        exif[270] = json.dumps(metadata, separators=(",",":"))
        exif[305] = "A55 desktop digital restoration"
        Image.fromarray(cv2.cvtColor(final,cv2.COLOR_BGR2RGB)).save(output,"JPEG",quality=95,exif=exif)
        metadata["processing_ms"] = round((time.monotonic()-start)*1000,1)
        return metadata
