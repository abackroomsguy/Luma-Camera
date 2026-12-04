#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if (($# == 0)) || [[ "$1" == --* ]]; then set -- serve "$@"; fi
exec .venv/bin/python run.py "$@"
