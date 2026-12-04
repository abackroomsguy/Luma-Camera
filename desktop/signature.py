"""Non-generative photographic development of an upright, sRGB BGR image."""
from dataclasses import asdict, dataclass, replace
from functools import lru_cache
import hashlib
import logging
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

CHECKPOINT = "mobilenet_v3_small-047dcff4.pth"
CHECKSUM = "047dcff4addef86ea5bc2eff13c9614dc11f47ab1160d0a71a25e7db994f4e1f"
STYLES = ("authentic", "signature", "vivid", "cinematic", "portrait", "night", "aviation", "film")
LUMA = (.0722, .7152, .2126)
LOG = logging.getLogger(__name__)


@dataclass(frozen=True)
class Recipe:
    exposure_ev: float = 0.0
    shadows: float = .04
    highlights: float = .06
    contrast: float = .055
    black_lift: float = 0.0
    vibrance: float = .06
    warmth: float = 0.0
    separation: float = 0.0
    texture: float = .09
    dehaze: float = 0.0
    denoise: float = .12
    subject_lift: float = 0.0
    sky_control: float = .03
    vignette: float = 0.0


PRESETS = {
    "authentic": Recipe(shadows=.015, highlights=.02, contrast=.015, vibrance=.018, texture=.025, denoise=.05, sky_control=.0),
    "signature": Recipe(),
    "vivid": Recipe(shadows=.045, highlights=.075, contrast=.12, vibrance=.22, texture=.12, sky_control=.09),
    "cinematic": Recipe(shadows=.055, highlights=.13, contrast=.04, black_lift=.0035, vibrance=-.08, separation=.085,
                        subject_lift=.04, sky_control=.05, vignette=.07),
    "portrait": Recipe(exposure_ev=.035, shadows=.085, highlights=.08, contrast=.018, warmth=.025, vibrance=.03,
                       texture=.025, denoise=.21, subject_lift=.075, sky_control=.02, vignette=.055),
    "night": Recipe(exposure_ev=.04, shadows=.10, highlights=.16, contrast=.045, vibrance=.04, texture=.035, denoise=.48,
                     sky_control=.025),
    "aviation": Recipe(shadows=.05, highlights=.13, contrast=.075, vibrance=.05, texture=.12, dehaze=.15,
                       subject_lift=.035, sky_control=.12),
    "film": Recipe(shadows=.041, highlights=.15, contrast=.06, black_lift=.005, vibrance=-.06, warmth=.028,
                    separation=.025, denoise=.16, texture=.03, vignette=.04),
}


def thumbnail(bgr, max_side=640):
    h, w = bgr.shape[:2]
    factor = min(1., max_side / max(w, h))
    return cv2.resize(bgr, (max(1, round(w * factor)), max(1, round(h * factor))), interpolation=cv2.INTER_AREA)


@lru_cache(maxsize=1)
def _load_classifier(path):
    import torch
    from torchvision.models import MobileNet_V3_Small_Weights, mobilenet_v3_small

    if hashlib.sha256(path.read_bytes()).hexdigest() != CHECKSUM:
        raise ValueError("Unexpected MobileNetV3 weight checksum")
    spec = MobileNet_V3_Small_Weights.IMAGENET1K_V1
    model = mobilenet_v3_small()
    model.load_state_dict(torch.load(path, map_location="cpu", weights_only=True))
    return model.eval(), spec.transforms(), spec.meta["categories"]


def _semantic_hint(small, models):
    path = Path(models).resolve() / CHECKPOINT if models else None
    if not path or not path.is_file():
        return None, None
    try:
        import torch
        model, transform, categories = _load_classifier(path)
        # CPU inference shares neither a CUDA context nor the restoration memory pool.
        # Avoid oversubscribing all CPU cores for this single 224 px tensor.
        if torch.get_num_threads() > 5:
            torch.set_num_threads(5)
        image = Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB))
        with torch.inference_mode():
            scores = model(transform(image)[None]).softmax(1)[0].topk(3)
        best = [(categories[i].lower(), float(p)) for p, i in zip(scores.values, scores.indices)]

        for label, score in best:
            if score < .2:
                break
            if label in {"airliner", "airship", "warplane", "wing", "space shuttle"}:
                return "aircraft", label
            if label in {"groom", "ballplayer", "scuba diver"}:
                return "portrait", label
            if label in {"bakery", "restaurant", "library", "barbershop", "studio couch", "wardrobe", "bookcase"}:
                return "indoor", label
            if label in {"church", "palace", "castle", "monastery", "fountain", "dome", "mosque", "bell cote"}:
                return "architecture", label
            if label in {"pizza", "plate", "cheeseburger", "hotdog", "ice cream", "guacamole", "bagel", "burrito",
                         "pot pie", "chocolate sauce", "carbonara", "trifle", "meat loaf", "consomme"}:
                return "food", label
            if label in {"volcano", "cliff", "seashore", "lakeside", "sandbar", "promontory", "valley",
                         "geyser", "alp", "coral reef", "trench"}:
                return "landscape", label
            if int(scores.indices[0]) < 398 and label == best[0][0]:
                return "wildlife", label
        return None, best[0][0]
    except (ImportError, OSError, RuntimeError, ValueError):
        LOG.warning("Signature scene model unavailable, using image statistics", exc_info=True)
        return None, None


def _luminance(image):
    return cv2.transform(image, np.asarray([LUMA], dtype=np.float32))


def _smooth(lo, hi, values):
    t = np.clip((values - lo) / (hi - lo), 0, 1)
    return t * t * (3 - 2 * t)


def _analyse(small, models):
    values = small.astype(np.float32) / 255
    luma = _luminance(values)
    b, g, r = cv2.split(values)
    lo, median, high = map(float, np.percentile(luma, (8, 50, 95)))
    yy = np.linspace(0, 1, luma.shape[0], dtype=np.float32)[:, None]
    blue = _smooth(.025, .14, b-r) * (1 - _smooth(.42, .78, yy)) * _smooth(.23, .62, luma)
    foliage = float(np.mean((g-r > .035) & (g-b > .05)))
    warm_sky = float(np.mean((yy < .54) & (r-g > .09) & (g-b > .025) & (luma > .28)))
    skin = _smooth(.02, .10, r-b) * _smooth(-.005, .044, r-g)
    skin *= (1 - _smooth(.085, .20, g-b)) * _smooth(.16, .40, luma) * (1 - _smooth(.84, .99, luma))
    skin *= (1 - blue)
    local = cv2.GaussianBlur(luma, (0, 0), 2)
    flat_sky = blue * (1-_smooth(.012, .055, np.abs(luma-local)))
    subject = np.clip(skin + _smooth(.025, .12, np.abs(luma-local)) * (1 - flat_sky) * .35, 0, 1)

    if median < .245 and high < .69:
        scene, label = "night", None
    elif warm_sky > .10 and median < .57:
        scene, label = "sunset", None
    else:
        scene, label = _semantic_hint(small, models)
        if scene is None:
            center = skin[skin.shape[0]//4:3*skin.shape[0]//4+1, skin.shape[1]//4:3*skin.shape[1]//4+1]
            if float(np.mean(center)) > .33 and float(np.mean(center) - np.mean(skin)) > .12:
                scene = "portrait"
            elif high-median > .44 and lo < .19:
                scene = "backlit"
            elif float(np.mean(flat_sky)) > .09 or foliage > .1:
                scene = "landscape"
            else:
                scene = "general"

    neutral = (np.max(values, axis=2) - np.min(values, axis=2) < .11) & (luma > .25) & (luma < .79)
    if np.count_nonzero(neutral) > luma.size * .06 and scene not in {"sunset", "night"}:
        color = np.mean(values[neutral], axis=0)
        wb = tuple(float(v) for v in np.clip((float(color.mean()) / color) ** .42, .95, 1.05))
    else:
        wb = (1., 1., 1.)
    return scene, label, (lo, median, high), wb, cv2.merge((
        cv2.GaussianBlur(flat_sky,(0,0),2), cv2.GaussianBlur(subject,(0,0),3),
        cv2.GaussianBlur(skin,(0,0),2)
    ))


def _recipe(style, scene, levels):
    r = PRESETS[style]
    _, median, high = levels
    if style == "signature":
        if scene in {"night","portrait","aircraft"}:
            r = PRESETS[{"night":"night","portrait":"portrait","aircraft":"aviation"}[scene]]
        elif scene in {"landscape","architecture","wildlife"}:
            r = replace(r,vibrance=.11,texture=.12,dehaze=.10,sky_control=.08)
        elif scene == "sunset":
            r = replace(r,exposure_ev=0,shadows=.045,highlights=.10,vibrance=.075,sky_control=.04,warmth=.012)
        elif scene == "indoor":
            r = replace(r,shadows=.068,highlights=.09,vibrance=.05,denoise=.20)
        elif scene == "food":
            r = replace(r,shadows=.055,vibrance=.09,texture=.12,warmth=.016)
        elif scene == "backlit":
            r = replace(r,shadows=.125,highlights=.135,subject_lift=.10)
    if style == "authentic":
        return replace(r,exposure_ev=float(np.clip((.49-median)*.22,-.07,.07)))
    protection = np.clip((.98-high)*4, 0, 1)
    correction = float(np.clip((.50-median)*.70,-.18,.24))
    if scene in {"night", "sunset"}:
        correction = min(.04, correction)
    return replace(r,exposure_ev=r.exposure_ev + correction * (protection if correction > 0 else 1))


def _linearize(v):
    return np.where(v <= .04045, v / 12.92, ((v + .055) / 1.055) ** 2.4)


def encode_linear(v):
    return np.where(v <= .0031308, v * 12.92, 1.055 * np.maximum(v, 0) ** (1/2.4) - .055)


def _grade_tile(tile, masks, gains, r, strength, falloff):
    original = tile.astype(np.float32)/65535 if tile.dtype==np.uint16 else _linearize(tile.astype(np.float32) / 255)
    rgb = original * gains
    y = _luminance(rgb)
    blue, subject, skin = cv2.split(masks)
    max_rgb = np.max(rgb, axis=2)
    gain_headroom = 1 - _smooth(.55,.99,max_rgb)
    dark = _smooth(.009,.065,y) * (1 - _smooth(.12,.45,y))
    shoulder = _smooth(.36,.98,y) * (1-y)
    shadow = np.sqrt(np.maximum(y,0)) * (1-_smooth(.07,.45,y))
    midtone = (y-.20) * (1-_smooth(.28,.92,np.abs(y-.20)))

    target = y + y*(2**r.exposure_ev - 1)*gain_headroom
    target += shadow * r.shadows + midtone * r.contrast - shoulder * r.highlights
    target += r.black_lift * (1 - _smooth(.015,.25,y)) + subject * r.subject_lift * dark
    target -= blue * r.sky_control * shoulder
    blur_y = cv2.GaussianBlur(y,(0,0),1.3)
    detail = y-blur_y
    sharpness = (r.texture + r.dehaze * (1-.9*blue)) * (1-.74*skin) * (1-.65*dark)
    target += np.clip(detail,-.035,.035) * sharpness
    target = np.clip(target * (1-r.vignette*falloff),0,.998)

    chroma = rgb - y[:,:,None]
    # Reduce color noise in flat shadows while preserving contrast boundaries.
    smooth_chroma = cv2.GaussianBlur(chroma,(0,0),1.4)
    flatness = 1-_smooth(.004,.045,np.abs(detail))
    chroma += (smooth_chroma - chroma) * (r.denoise * dark * flatness)[:,:,None]
    saturation = np.clip(np.ptp(rgb,axis=2) / np.maximum(y,.08),0,1.5)
    vibrance = (1-skin*.87) * (1-np.minimum(saturation,1)*.7) * (1-blue*.45) * r.vibrance
    chroma *= (1+vibrance)[:,:,None]
    split = r.separation * ((1-_smooth(.05,.4,y)) - .8*_smooth(.25,.85,y)) * (1-.86*skin)
    split *= _smooth(.015,.10,y) * gain_headroom
    chroma += split[:,:,None] * np.float32((.12,.012,-.11))
    # Preserve hue close to gamut edges by compressing chroma around luminance.
    chroma = chroma * np.clip(target / np.maximum(y,.015),.58,1.28)[:,:,None]
    pos = np.max(chroma,axis=2)
    neg = -np.min(chroma,axis=2)
    gamut = np.minimum((1-target)/np.maximum(pos,1e-6),target/np.maximum(neg,1e-6))
    result = target[:,:,None] + chroma * np.clip(gamut,0,1)[:,:,None]
    mix = original + (np.clip(result,0,1) - original) * strength
    return np.rint(encode_linear(np.clip(mix,0,1))*255).astype(np.uint8)


def grade(image, style="signature", strength=100, mark=None, models=None, linear16=False):
    """Apply a deterministic recipe and return a new image and its editable parameters."""
    if style not in STYLES or type(strength) is not int or not 0 <= strength <= 100:
        raise ValueError("Unsupported photographic style or strength")
    if image.ndim != 3 or image.shape[2] != 3 or image.dtype != (np.uint16 if linear16 else np.uint8) or not image.size:
        raise ValueError("Unexpected BGR image shape or precision")
    mark = mark or (lambda _percent, _detail: None)
    if strength == 0:
        unchanged = np.rint(encode_linear(np.linspace(0,1,65536,dtype=np.float32))*255).astype(np.uint8)[image] if linear16 else image.copy()
        return unchanged, dict(style=style, strength=0, scene=None, settings={})
    mark(3,"Analyzing scene")
    sample = thumbnail(image)
    if linear16:
        sample = np.rint(encode_linear(sample.astype(np.float32) / 65535) * 255).astype(np.uint8)
    scene, label, levels, gains, masks = _analyse(sample,models if style == "signature" else None)
    r = _recipe(style,scene,levels)
    wb_amount = .28 if style == "authentic" else .85
    gains = 1 + (np.asarray(gains,dtype=np.float32) - 1) * wb_amount
    gains *= np.float32((1-r.warmth,1,1+r.warmth))
    h, w = image.shape[:2]
    result = np.empty(image.shape,dtype=np.uint8)
    nx = cv2.resize(masks,(w,masks.shape[0]),interpolation=cv2.INTER_LINEAR)
    x = np.square((np.arange(w,dtype=np.float32)+.5)/max(w,1)*2-1)[None,:]
    # Horizontal strips retain their filter halos and bound temporary float memory.
    for y in range(0,h,192):
        end = min(y+192,h)
        top, bottom = max(0,y-8), min(h,end+8)
        row = np.arange(top,bottom,dtype=np.float32)[:,None]
        my = ((row+.5)*masks.shape[0]/h-.5)
        left = np.arange(w,dtype=np.float32)[None,:]
        remapped = cv2.remap(nx,np.broadcast_to(left,(bottom-top,w)),
                             np.broadcast_to(my,(bottom-top,w)),cv2.INTER_LINEAR,borderMode=cv2.BORDER_REPLICATE)
        falloff = np.clip((x + np.square((row+.5)/h*2-1)-.39)/1.61,0,1)**2
        developed = _grade_tile(image[top:bottom],remapped,gains,r,strength/100,falloff)
        result[y:end] = developed[y-top:end-top]
        mark(6+91*end/h,"Developing photograph")
    return result, dict(style=style,strength=strength,scene=scene,semantic_label=label,
                        scene_classifier="mobilenet-v3-small" if label is not None else "image-statistics",
                        settings=asdict(r) | {"white_balance_bgr": [float(x) for x in gains]})
