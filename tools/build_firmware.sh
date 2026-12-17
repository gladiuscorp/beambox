#!/usr/bin/env bash
# Builds the bridge firmware once, signs it, and hands the same image to both
# apps, so the version each app shows can never drift from what it installs.
#
#   firmware/build/Beambox.ino.bin           unsigned, for flashing over a cable
#   firmware/build/Beambox.signed.bin        signed OTA image (Android bundles this)
#   firmware/build/firmware-manifest.json    version, size and SHA-256
#   ios/Beambox/Beambox.ino.bin              copy of the signed image for iOS
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FQBN="esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=default"
BUILD_DIR="$ROOT/firmware/build"

arduino-cli compile -b "$FQBN" --output-dir "$BUILD_DIR" "$ROOT/firmware/Beambox"
python3 "$ROOT/tools/firmware_signing.py" sign \
  "$BUILD_DIR/Beambox.ino.bin" "$BUILD_DIR/Beambox.signed.bin" \
  --manifest "$BUILD_DIR/firmware-manifest.json"
cp "$BUILD_DIR/Beambox.signed.bin" "$ROOT/ios/Beambox/Beambox.ino.bin"
echo "Signed image copied to iOS. Rebuild the Android app to bundle it there."
