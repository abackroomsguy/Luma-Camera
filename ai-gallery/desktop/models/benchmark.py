"""Measure resident and cold restoration on a deterministic textured chart."""

import json
import platform
import statistics
import subprocess
from datetime import datetime, timezone

import numpy as np
from PIL import Image
import torch

from . import restore, capabilities


def benchmark():
    y, x = np.indices((193, 257))
    image = Image.fromarray(
        np.stack(((x ^ y) % 256, (3 * x + y) % 256, (2 * y + x) % 256), axis=2).astype(
            "uint8"
        )
    )
    report = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "system": platform.platform(),
        "pytorch": torch.__version__,
        "cuda_toolkit": torch.version.cuda,
        "gpu": torch.cuda.get_device_name(),
        "compute_capability": torch.cuda.get_device_capability(),
        "driver": subprocess.check_output(
            ["nvidia-smi", "--query-gpu=driver_version", "--format=csv,noheader"],
            text=True,
        ).strip(),
        "input": list(image.size),
        "runs": [],
    }
    original = image.tobytes()
    for model, info in capabilities().items():
        for scale in info["scales"]:
            if model == "supir" and scale != 1:
                continue
            timings = []
            for n in range(1 if model == "supir" else 4):
                opts = {"scale": scale, "cache_model": n != 3}
                if model == "supir":
                    opts.update(steps=4, seed=71, context="colored test chart")
                result, meta = restore(model, image, opts)
                assert (
                    result.size == (image.width * scale, image.height * scale)
                    and original == image.tobytes()
                )
                timings.append(meta["processing_seconds"])
            report["runs"].append(
                {
                    "model": model,
                    "scale": scale,
                    "output": result.size,
                    "cold_seconds": timings[0],
                    "warm_seconds": timings[1:],
                    "warm_median_seconds": statistics.median(timings[1:])
                    if len(timings) > 1
                    else None,
                    "metadata": meta,
                }
            )
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    benchmark()
