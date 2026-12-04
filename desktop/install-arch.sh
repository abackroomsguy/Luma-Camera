#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if ! command -v uv >/dev/null; then
    echo 'Install the Arch uv package and run this installer again.' >&2
    exit 1
fi
uv venv --allow-existing --python 3.11 .venv
uv pip install --python .venv/bin/python --index-url https://download.pytorch.org/whl/cu128 torch==2.11.0 torchvision==0.26.0
uv pip install --python .venv/bin/python -r requirements.txt
.venv/bin/python download-models.py
.venv/bin/python - <<'PY'
import torch
device = torch.cuda.get_device_name()
print(device, torch.__version__, torch.cuda.get_device_capability())
print("CUDA arithmetic",torch.ones(1,device="cuda").add(1).item())
PY
