"""Desktop image restoration. OpenCV works in BGR; Spandrel expects RGB."""
import gc
import io
import math
import logging
import time
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageCms, ImageOps

from signature import grade

MODELS = {
    "swinir": "002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth",
    "realesrgan": "RealESRGAN_x2plus.pth",
}
MAX_PIXELS = 52_000_000


def load_crop(source, crop, color_manage=False):
    with Image.open(source) as image:
        if image.format != "JPEG" or image.width * image.height > MAX_PIXELS:
            raise ValueError("Expected a JPEG of at most 52 megapixels")
        upright = ImageOps.exif_transpose(image)
        w, h = upright.size
        cw, ch = max(1, round(w / crop)), max(1, round(h / crop))
        x, y = (w - cw) // 2, (h - ch) // 2
        roi = upright.crop((x, y, x + cw, y + ch)).convert("RGB")
        profile = image.info.get("icc_profile")
        if color_manage and profile:
            try:
                roi = ImageCms.profileToProfile(
                    roi,ImageCms.ImageCmsProfile(io.BytesIO(profile)),ImageCms.createProfile("sRGB"),outputMode="RGB")
            except (OSError,ValueError,ImageCms.PyCMSError):
                logging.getLogger(__name__).warning("Could not convert JPEG ICC profile, using sRGB")
        return cv2.cvtColor(np.asarray(roi), cv2.COLOR_RGB2BGR), (w, h)


def thumbnail(img, limit=832):
    h, w = img.shape[:2]
    scale = min(1.0, limit / max(h, w))
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    return cv2.resize(gray, (max(1, round(w*scale)), max(1, round(h*scale))),
                      interpolation=cv2.INTER_AREA).astype(np.float32)


def fuse(paths, crop, mark, enable=True, exposure_fusion=False):
    """Align most focused exposure first and gate occluded/moving pixels."""
    base, size = load_crop(paths[0], crop, exposure_fusion)
    if not enable or len(paths) == 1:
        return base, size, 1, 1
    scores = []
    for i, path in enumerate(paths):
        mark(2 + 8*i/len(paths), "Measuring focus")
        frame, dims = load_crop(path, crop, exposure_fusion)
        if dims != size:
            raise ValueError("Burst frames must have the same upright dimensions")
        gray = thumbnail(frame)
        score = cv2.Laplacian(gray, cv2.CV_32F).var()
        if exposure_fusion:
            clipping = np.mean((gray < 9) | (gray > 246))
            score *= max(.35,1-clipping*1.6)
        scores.append(float(score))
    del frame
    best = int(np.argmax(scores))
    base, _ = load_crop(paths[best], crop, exposure_fusion)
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
        frame, _ = load_crop(path, crop, exposure_fusion)
        sample = thumbnail(frame)
        (dx, dy), confidence = cv2.phaseCorrelate(ref.copy(), sample, window)
        dx *= w/ref.shape[1]
        dy *= h/ref.shape[0]
        if confidence < 0.12 or not math.isfinite(dx+dy) or abs(dx)>w*.15 or abs(dy)>h*.15:
            continue
        mat = np.float32([[scale, 0, (scale-1)/2 - dx*scale],
                          [0, scale, (scale-1)/2 - dy*scale]])
        aligned = cv2.warpAffine(frame, mat, out_size, flags=cv2.INTER_CUBIC,
                                 borderMode=cv2.BORDER_REPLICATE)
        # Brightness matching excludes clipped pixels. Capture metadata may vary,
        # and a JPEG gain is only an approximation near its toe and shoulder.
        weight = None
        if exposure_fusion:
            available = (ref > 29) & (ref < 221) & (sample > 25) & (sample < 227)
            if np.mean(available) >= .16:
                ratio = float(np.median(ref[available]) / max(1.,np.median(sample[available])))
                if .52 <= ratio <= 1.85 and abs(ratio-1) >= .08:
                    weight = _exposure_match(reference,aligned,ratio)
        if weight is None:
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
        if np.mean(weight) < (.025 if exposure_fusion else .15):
            continue
        total += aligned * weight[:, :, None]
        weights += weight
        accepted += 1
    np.divide(total, weights[:, :, None], out=total)
    return np.clip(total, 0, 255).astype(np.uint8), size, accepted, scale


def _exposure_match(reference, aligned, ratio):
    """Match one registered exposure and weight partial recoverable shadows and highlights."""
    raw_luma = cv2.cvtColor(aligned, cv2.COLOR_BGR2GRAY)
    ref_luma = cv2.cvtColor(reference, cv2.COLOR_BGR2GRAY)
    cv2.multiply(aligned, (ratio,ratio,ratio,0), dst=aligned)
    shifted = cv2.cvtColor(aligned, cv2.COLOR_BGR2GRAY)
    difference = cv2.absdiff(ref_luma,shifted).astype(np.float32)
    match = np.clip(1 - difference/31, 0, 1)**2
    # Prefer the source with headroom in the direction where it can add signal.
    if ratio > 1:
        useful = np.clip((ref_luma.astype(np.float32)-145)/100,.16,1)
    else:
        useful = np.clip((113-ref_luma.astype(np.float32))/90,.16,1)
    exposed = np.clip((raw_luma.astype(np.float32)-6)/29,0,1)
    exposed *= np.clip((250-raw_luma.astype(np.float32))/26,0,1)
    return match * useful * exposed


def _result_exif(source, details):
    import json
    # Preserve capture metadata that still describes the derived frame. A new
    # IFD omits stale dimensions, built-in previews, location and maker notes.
    exif = Image.Exif()
    with Image.open(source) as image:
        original = image.getexif()
        for key in (271,272,306,315):
            if key in original:
                exif[key] = original[key]
        sub = original.get_ifd(34665)
        if sub:
            exif[34665] = {key:sub[key] for key in (33434,33437,34855,36867,36868,37386,42036) if key in sub}
    exif[270] = json.dumps(details,separators=(",",":"))
    exif[305] = "Luma photographic development"
    return exif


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

    def process(self, paths, output, mode, crop, model_name, mark, deconvolve=False, color=False,
                style="signature", strength=100):
        start = time.monotonic()
        develop = mode == "SIGNATURE"
        src, size, accepted, fusion_scale = fuse(paths, crop, mark,
            enable=mode!="OFF" and (not develop or strength > 0), exposure_fusion=develop)
        chosen = None
        grading = {}
        if develop:
            src, grading = grade(src,style,strength,mark=lambda p,d: mark(34+p*.57,d),models=self.models)
        elif mode != "OFF":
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
            factor = {"NATURAL":.32, "GUIDED":.62}.get(mode,.85)
            src = cv2.addWeighted(original, 1-factor, restored, factor, 0)
            src = cv2.addWeighted(src, 1.15, cv2.GaussianBlur(src,(0,0),.9), -.15, 0)
            if color:
                mean = np.array(cv2.mean(src)[:3])
                gain = np.clip(mean.mean()/np.maximum(mean, 1), .92, 1.08)
                src = cv2.transform(src, np.diag(gain).astype(np.float32))
        if mode == "GUIDED":
            src, grading = grade(src,style,strength,mark=lambda p,d: mark(91+p*.02,d),models=self.models)
        mark(94, "Encoding")
        final = cv2.resize(src, size, interpolation=cv2.INTER_CUBIC)
        metadata = {"mode": mode, "model": chosen, "generative": chosen == "realesrgan",
                    "backend": ("opencv" if chosen is None else getattr(self.model, "backend", "pytorch")),
                    "digital_crop":crop, "frames_received":len(paths),"frames_fused":accepted,
                    "fusion_grid":fusion_scale,"width":size[0],"height":size[1]} | grading
        exif = _result_exif(paths[0],metadata)
        Image.fromarray(cv2.cvtColor(final,cv2.COLOR_BGR2RGB)).save(output,"JPEG",quality=95,exif=exif)
        metadata["processing_ms"] = round((time.monotonic()-start)*1000,1)
        return metadata
