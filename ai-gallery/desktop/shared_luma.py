"""Load explicitly named Luma processing components from the sibling camera project."""

from functools import lru_cache
import importlib.util
from pathlib import Path
import sys

CAMERA_DESKTOP = Path(__file__).resolve().parents[2] / "desktop"


@lru_cache(maxsize=2)
def shared_module(name):
    if name not in ("signature", "gpu_lease"):
        raise ValueError(f"Unknown shared Luma module: {name}")
    path = CAMERA_DESKTOP / f"{name}.py"
    if not path.is_file():
        return None
    module_name = f"luma_shared_{name}"
    spec = importlib.util.spec_from_file_location(module_name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    try:
        spec.loader.exec_module(module)
    except Exception:
        sys.modules.pop(module_name, None)
        raise
    return module


def validate_development(settings):
    if settings.get("model") != "signature":
        return
    signature = shared_module("signature")
    style = settings.get("style", "signature")
    strength = settings.get("strength", 65)
    if signature is None:
        raise ValueError("Luma Signature is unavailable")
    if (
        not isinstance(style, str)
        or style not in signature.STYLES
        or type(strength) is not int
        or not 0 <= strength <= 100
    ):
        raise ValueError("Select a photographic style and a strength from 0 to 100")
