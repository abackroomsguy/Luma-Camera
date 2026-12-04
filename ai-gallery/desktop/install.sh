#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
uv venv --allow-existing --python 3.11 .venv
uv pip install --python .venv/bin/python --index-url https://download.pytorch.org/whl/cu128 torch==2.11.0 torchvision==0.26.0
uv pip install --python .venv/bin/python -r requirements.txt
.venv/bin/python models/install.py
