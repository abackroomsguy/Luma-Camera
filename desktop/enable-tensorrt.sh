#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
uv pip install --python .venv/bin/python 'tensorrt-cu12==10.13.3.9' 'onnx==1.20.1'
.venv/bin/python tensorrt_rrdb.py
