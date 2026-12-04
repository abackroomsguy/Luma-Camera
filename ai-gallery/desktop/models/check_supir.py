"""Measure regional SUPIR output on hardware and check preservation outside the mask."""

import argparse
import hashlib
import json
from datetime import datetime, timezone

import numpy as np
from PIL import Image
import torch

from . import restore
from .supir import mask_for


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--precision", default="fp16")
    args = parser.parse_args()
    y, x = np.indices((257, 385))
    image = Image.fromarray(
        np.stack(((x ^ y) % 256, (3 * x + y) % 256, (2 * y + x) % 256), axis=2).astype(
            "uint8"
        )
    )
    before = np.array(image)
    region = {
        "context": "color calibration chart",
        "text_hint": "R50",
        "feather": 0,
        "shapes": [{"tool": "rectangle", "points": [[0.05, 0.05], [0.75, 0.9]]}],
    }
    opts = {
        "scale": 1,
        "precision": args.precision,
        "seed": 92,
        "steps": 4,
        "tile_size": 512,
        "tile_overlap": 32,
        "regions": [region],
        "vram_budget_gib": 8,
    }
    output, meta = restore("supir", image, opts)
    after = np.array(output)
    mask = np.array(mask_for(image.size, region)) > 0
    assert np.array_equal(before, np.array(image)) and np.array_equal(
        before[~mask], after[~mask]
    )
    assert np.any(before[mask] != after[mask]) and after[mask].std() > 5
    print(
        json.dumps(
            {
                "timestamp": datetime.now(timezone.utc).isoformat(),
                "gpu": torch.cuda.get_device_name(),
                "input_size": image.size,
                "output_size": output.size,
                "original_untouched": True,
                "unselected_pixels_identical": True,
                "affected_pixels": int(
                    np.count_nonzero(np.any(before != after, axis=2))
                ),
                "input_pixel_sha256": hashlib.sha256(before.tobytes()).hexdigest(),
                "output_pixel_sha256": hashlib.sha256(after.tobytes()).hexdigest(),
                "metadata": meta,
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
