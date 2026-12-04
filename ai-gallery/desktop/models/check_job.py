"""Integration check for neural restoration through the gallery's image/sidecar pipeline."""

from hashlib import file_digest
import json
from pathlib import Path
import tempfile

import numpy as np
from PIL import Image


def main():
    from service import process
    from . import capabilities

    source = Image.fromarray(
        np.random.default_rng(42).integers(0, 256, (77, 101, 3), dtype="uint8")
    )
    for model, spec in capabilities().items():
        if model == "supir":
            continue
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            path = folder / "source-00.bin"
            source.save(path, "JPEG")
            with path.open("rb") as f:
                checksum = file_digest(f, "sha256").hexdigest()
            scale = spec["scales"][0]
            process(folder, {"model": model, "scale": scale}, lambda *args: None)
            report = json.loads((folder / "result.json").read_text())
            with path.open("rb") as f:
                assert (
                    checksum
                    == file_digest(f, "sha256").hexdigest()
                    == report["original_hash"]
                )
            with Image.open(folder / "result.png") as output:
                assert output.size == (source.width * scale, source.height * scale)
            print(model, "OK")


if __name__ == "__main__":
    main()
