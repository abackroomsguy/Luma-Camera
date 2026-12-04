#!/usr/bin/env python3
"""Download verified upstream checkpoints into the private model directory."""
import argparse
import hashlib
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.request import urlopen

MODELS = {
    "mobilenet_v3_small-047dcff4.pth": (
        "https://download.pytorch.org/models/mobilenet_v3_small-047dcff4.pth",
        "047dcff4addef86ea5bc2eff13c9614dc11f47ab1160d0a71a25e7db994f4e1f"),
    "RealESRGAN_x2plus.pth": (
        "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.1/RealESRGAN_x2plus.pth",
        "49fafd45f8fd7aa8d31ab2a22d14d91b536c34494a5cfe31eb5d89c2fa266abb"),
    "002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth": (
        "https://github.com/JingyunLiang/SwinIR/releases/download/v0.0/002_lightweightSR_DIV2K_s64w8_SwinIR-S_x2.pth",
        "193b229909ca89cd8b55de9c9e7fce146ae759d59dfcd78d8feb9dd1d6fa0fd7"),
}

def download(directory):
    directory.mkdir(exist_ok=True,parents=True)
    for name,(url,check) in MODELS.items():
        dest = directory/name
        if dest.exists() and hashlib.sha256(dest.read_bytes()).hexdigest()==check:
            print(f"Verified {name}")
            continue
        with NamedTemporaryFile(dir=directory,delete=False) as tmp:
            path = Path(tmp.name)
        try:
            h = hashlib.sha256()
            with urlopen(url,timeout=60) as response, path.open("wb") as file:
                while data:=response.read(1<<20):
                    h.update(data)
                    file.write(data)
            if h.hexdigest()!=check:
                raise RuntimeError(f"Upstream hash mismatch for {name}")
            os.replace(path,dest)
            print(f"Downloaded and verified {name}")
        finally:
            path.unlink(missing_ok=True)

if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir",type=Path,default=Path(__file__).parent/"models")
    download(parser.parse_args().dir)
