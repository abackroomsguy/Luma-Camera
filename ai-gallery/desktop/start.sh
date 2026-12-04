#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
python=.venv/bin/python
[[ -x $python ]] || { echo "Run desktop/install.sh to install the gallery environment." >&2; exit 1; }
exec "$python" service.py "$@"
