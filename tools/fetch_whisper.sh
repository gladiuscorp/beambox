#!/usr/bin/env bash
# Fetches the whisper.cpp sources the native build compiles against.
set -euo pipefail
DIR="$(cd "$(dirname "$0")/.." && pwd)/android/third_party/whisper.cpp"
REV="233fe1fc9b48a09e361d3594520838ca266537fe"
if [ -d "$DIR/.git" ]; then
  if ! git -C "$DIR" diff --quiet || ! git -C "$DIR" diff --cached --quiet; then
    echo "Refusing to replace local whisper.cpp changes in $DIR" >&2
    exit 1
  fi
  if [ "$(git -C "$DIR" rev-parse HEAD)" = "$REV" ]; then
    echo "Pinned whisper.cpp revision is already present"
    exit 0
  fi
  echo "Checking out pinned whisper.cpp revision $REV"
  git -C "$DIR" fetch --depth 1 origin "$REV"
  git -C "$DIR" checkout --detach "$REV"
else
  echo "Cloning whisper.cpp into $DIR"
  mkdir -p "$DIR"
  git -C "$DIR" init
  git -C "$DIR" remote add origin https://github.com/ggml-org/whisper.cpp
  git -C "$DIR" fetch --depth 1 origin "$REV"
  git -C "$DIR" checkout --detach "$REV"
fi
