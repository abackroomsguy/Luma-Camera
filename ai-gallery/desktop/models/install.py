"""Install authenticated model bytes without coupling the gallery to the camera runtime."""

import argparse
from hashlib import file_digest
from pathlib import Path
import shutil
import tempfile
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parent
WEIGHTS = ROOT / "weights"
COMFY = ROOT / "runtime" / "ComfyUI"
ESRGAN = "https://github.com/xinntao/Real-ESRGAN/releases/download/"
SWINIR = "https://github.com/JingyunLiang/SwinIR/releases/download/v0.0/"
HF = "https://huggingface.co/"
CHECKPOINTS = {
    "RealESRGAN_x2plus.pth": (
        ESRGAN + "v0.2.1/",
        "49fafd45f8fd7aa8d31ab2a22d14d91b536c34494a5cfe31eb5d89c2fa266abb",
    ),
    "RealESRGAN_x4plus.pth": (
        ESRGAN + "v0.1.0/",
        "4fa0d38905f75ac06eb49a7951b426670021be3018265fd191d2125df9d682f1",
    ),
    "002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth": (
        SWINIR,
        "193b229909ca89cd8b55de9c9e7fce146ae759d59dfcd78d8feb9dd1d6fa0fd7",
    ),
    "005_colorDN_DFWB_s128w8_SwinIR-M_noise15.pth": (
        SWINIR,
        "917cd972f7ba80786871add249ad43e4477ce2db59b4ad63e2fa446f7221d013",
    ),
}
SUPIR = {
    "SUPIR-v0Q_fp16.safetensors": (
        "model_patches",
        HF + "Kijai/SUPIR_pruned/resolve/main/",
        "3eef33ec7633122ca23b1e5ef167faa048b5a0845768694d5e8070138ac013ce",
    ),
    "sd_xl_base_1.0_0.9vae.safetensors": (
        "checkpoints",
        HF + "stabilityai/stable-diffusion-xl-base-1.0/resolve/main/",
        "e6bb9ea85bbf7bf6478a7c6d18b71246f22e95d41bcdd80ed40aa212c33cfeff",
    ),
}


def digest(path):
    with path.open("rb") as f:
        return file_digest(f, "sha256").hexdigest()


def install(name, url, expected, target, reuse=None):
    target.mkdir(parents=True, exist_ok=True)
    dest = target / name
    if dest.exists() and digest(dest) == expected:
        return
    with tempfile.NamedTemporaryFile(dir=target, delete=False) as out:
        temp = Path(out.name)
    try:
        if reuse and (reuse / name).is_file() and digest(reuse / name) == expected:
            shutil.copyfile(reuse / name, temp)
        else:
            with urlopen(url + name, timeout=90) as response, temp.open("wb") as out:
                shutil.copyfileobj(response, out, length=4 << 20)
        if digest(temp) != expected:
            raise ValueError(f"{name} checksum mismatch")
        temp.replace(dest)
        print(f"Installed {name}", flush=True)
    finally:
        temp.unlink(missing_ok=True)


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--supir", action="store_true")
    args.add_argument("--reuse", type=Path)
    opt = args.parse_args()
    for name, (url, checksum) in CHECKPOINTS.items():
        install(name, url, checksum, WEIGHTS, opt.reuse)
    if opt.supir:
        for name, (subdir, url, checksum) in SUPIR.items():
            install(name, url, checksum, COMFY / "models" / subdir)
