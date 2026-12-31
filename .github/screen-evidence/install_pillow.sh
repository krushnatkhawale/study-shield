#!/usr/bin/env bash
# Use prebuilt Pillow wheels; do not compile Pillow from source.
set -euo pipefail

python3 -m pip install --user --only-binary=:all: pillow==13.0.0 || \
  python3 -m pip install --user --break-system-packages --only-binary=:all: pillow==13.0.0
