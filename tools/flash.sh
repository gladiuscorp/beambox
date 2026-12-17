#!/usr/bin/env bash
# Compiles and flashes the ESP32-S3 bridge firmware.
#
# Plug the board in via its UART/COM port for flashing. Once flashed, move the
# cable to the board's *USB* (native OTG) port and into the computer you want to
# type on — that is the port the HID keyboard appears on.
set -euo pipefail

FQBN="esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=default"
# BEAMBOX_ERASE=1 wipes all flash first, NVS included: the board forgets its
# passkey, pairings and sealed flag, and makes a new passkey on first boot.
UPLOAD_FQBN="$FQBN"
if [ "${BEAMBOX_ERASE:-}" = "1" ]; then UPLOAD_FQBN="$FQBN,EraseFlash=all"; fi
SKETCH="$(cd "$(dirname "$0")/.." && pwd)/firmware/Beambox"

PORT="${1:-}"
if [ -z "$PORT" ]; then
  # Only auto-select a board that arduino-cli positively identifies as the
  # target. Generic matches such as "USB" can flash an unrelated attached MCU.
  CANDIDATES=$(arduino-cli board list | awk '
    /esp32:esp32:esp32s3|ESP32-S3/ { if (!seen[$1]++) print $1 }
  ')
  COUNT=$(printf '%s\n' "$CANDIDATES" | awk 'NF { n++ } END { print n + 0 }')
  if [ "$COUNT" -eq 1 ]; then
    PORT="$CANDIDATES"
  elif [ "$COUNT" -gt 1 ]; then
    echo "Multiple ESP32-S3 boards detected. Pass the intended port explicitly:" >&2
    printf '%s\n' "$CANDIDATES" | sed 's/^/  /' >&2
    exit 1
  fi
fi
if [ -z "$PORT" ]; then
  echo "No board detected. Pass the port explicitly:  $0 /dev/cu.usbmodemXXXX" >&2
  arduino-cli board list >&2
  exit 1
fi

BUILD_DIR="$(cd "$(dirname "$0")/.." && pwd)/firmware/build"
echo "Compiling…"
arduino-cli compile -b "$FQBN" --output-dir "$BUILD_DIR" "$SKETCH"
echo "Uploading to $PORT…"
arduino-cli upload -b "$UPLOAD_FQBN" -p "$PORT" --input-dir "$BUILD_DIR" "$SKETCH"
echo "Done. Move the cable to the board's USB port to use it as a keyboard."
