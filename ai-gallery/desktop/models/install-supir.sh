#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
repo=runtime/ComfyUI
revision=66c6fd4c0416e0db7b2d86df626ee7fb5b6b0d68
mkdir -p runtime
if [[ ! -d "$repo/.git" ]]; then git init -q "$repo"; fi
if ! git -C "$repo" cat-file -e "$revision^{commit}" 2>/dev/null; then
    git -C "$repo" fetch --depth=1 https://github.com/Comfy-Org/ComfyUI.git "$revision"
fi
git -C "$repo" checkout --detach "$revision"
uv venv --allow-existing --python 3.11 runtime/.venv
py=runtime/.venv/bin/python
uv pip install --python "$py" --index-url https://download.pytorch.org/whl/cu128 torch==2.11.0 torchvision==0.26.0
uv pip install --python "$py" -r "$repo/requirements.txt"
"$py" install.py --supir
