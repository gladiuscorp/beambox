// Beambox BLE protocol — shared contract between Android app and ESP32-S3 firmware.
//
// Service exposes three characteristics:
//   TEXT  (write, write-no-response)  UTF-8 fragments, appended to a staging buffer
//   CTL   (write)                     1-byte opcode + optional payload
//   STAT  (read, notify)              9-byte status frame
//
// Flow: CTL_BEGIN -> N x TEXT writes -> CTL_COMMIT. The firmware only touches the
// USB keyboard on COMMIT, so a partially-received message can never be half-typed.

#pragma once
#include <stdint.h>

#define BMB_SERVICE_UUID "6b1d0001-8f2a-4a1e-9c5b-2f7d3e4a5b60"
#define BMB_TEXT_UUID    "6b1d0002-8f2a-4a1e-9c5b-2f7d3e4a5b60"
#define BMB_CTL_UUID     "6b1d0003-8f2a-4a1e-9c5b-2f7d3e4a5b60"
#define BMB_STAT_UUID    "6b1d0004-8f2a-4a1e-9c5b-2f7d3e4a5b60"
#define BMB_OTA_UUID     "6b1d0005-8f2a-4a1e-9c5b-2f7d3e4a5b60"
#define BMB_FWVER_UUID   "6b1d0006-8f2a-4a1e-9c5b-2f7d3e4a5b60"

// Monotonically increasing bridge firmware version. Android compares this
// against its bundled Beambox.ino.bin to offer one-tap BLE OTA updates.
#define BMB_FW_VERSION 5

// Firmware embeds this tag so anyone holding an image (the apps, this board
// checking an OTA) can read its version from the bytes themselves.
#define BMB_STR_(x) #x
#define BMB_STR(x) BMB_STR_(x)
#define BMB_VERSION_TAG_PREFIX "BEAMBOX_FW_VERSION="

// Signed OTA images: the firmware binary followed by an 80-byte trailer.
//   [0..71]  ECDSA P-256 / SHA-256 signature of the binary, DER, zero padded
//   [72]     signature length in bytes
//   [73..79] magic "BMBSIG1"
// The SHA-256 in CTL_OTA_BEGIN covers binary + trailer; the signature covers
// the binary alone and is checked against the public key in ota_pubkey.h.
#define BMB_SIG_TRAILER_LEN 80
#define BMB_SIG_MAGIC "BMBSIG1"

// Control bytes that ride in the TEXT stream:
//   0x11-0x14  cursor down/up/left/right
//   0x15       soft line break: Shift+Enter. Inserts a line in editors and
//              chat boxes without submitting. Older firmware drops it.

// CTL opcodes
enum : uint8_t {
  CTL_BEGIN      = 0x01,  // clear staging buffer, start a new message
  CTL_COMMIT     = 0x02,  // payload[0..1]: transaction id; type staged text
  CTL_ABORT      = 0x03,  // discard staging buffer
  CTL_SET_OS     = 0x04,  // payload[0]: 0=mac 1=windows 2=linux (non-ASCII strategy)
  CTL_SET_DELAY  = 0x05,  // payload[0]: per-keystroke delay in ms (0-50)
  CTL_SET_ENTER  = 0x06,  // payload[0]: 0/1 press Enter after commit
  CTL_PING       = 0x07,  // ask for a STAT notify
  CTL_UNDO       = 0x08,  // payload[0..1]: transaction id; undo last COMMIT
  CTL_SET_ALT    = 0x09,  // payload[0]: 0/1 type punctuation as Windows Alt codes
  CTL_SET_TARGET = 0x0A,  // payload[0]: 0=type over USB, 1=type over Bluetooth
  CTL_SET_PASTE  = 0x0B,  // payload[0]: ASCII char to emit as paste, 0 = off
  CTL_SET_LAYOUT = 0x0C,  // payload[0]: 0=host uses US layout, 1=UK
  CTL_BACKSPACE  = 0x0D,  // payload[0..1]: erase this many characters (LE)
  CTL_LISTENING  = 0x0E,  // payload[0]: 0/1 the phone is recording speech
  CTL_OTA_BEGIN  = 0x10,  // payload[0..3]: u32 size (LE), [4..35]: expected SHA-256
  CTL_OTA_COMMIT = 0x11,  // payload[0..1]: transaction id; verify SHA-256, flash & reboot
  CTL_OTA_ABORT  = 0x12,  // discard in-progress OTA update
};

// STAT frame:
// [state, flags, buffered_lo, buffered_hi, undoable_lo, undoable_hi,
//  result, transaction_lo, transaction_hi]
enum : uint8_t {
  ST_IDLE = 0x00, ST_RECEIVING = 0x01, ST_TYPING = 0x02, ST_ERROR = 0xFF,
};

// Terminal result for the transaction named in the final two STAT bytes.
// RESULT_NONE is used for status frames that are not transaction completions.
enum : uint8_t {
  RESULT_OK       = 0x00,
  RESULT_NONE     = 0x01,
  RESULT_OVERFLOW = 0x02,
  RESULT_NO_USB   = 0x03,
  RESULT_DROPPED  = 0x04,
  RESULT_BUSY     = 0x05,
  RESULT_NOTHING  = 0x06,
  RESULT_OTA_FAIL = 0x07,
  RESULT_OTA_HASH = 0x08,
  RESULT_OTA_SIG  = 0x09,  // image not signed with the Beambox release key
  RESULT_OTA_OLD  = 0x0A,  // image is older than the running firmware
  // The computer went away (cable pulled, sleep, Bluetooth host dropped) part
  // way through typing. The undoable count says how much did get typed.
  RESULT_HOST_LOST = 0x0B,
};

// Host-state ladder. USB HID carries no notion of input focus, so this is as
// close as the protocol can get to "the computer is ready for text":
//   USB_READY  - the HID interface is enumerated (a cable to a live port)
//   HOST_AWAKE - the bus is not suspended, so the machine is not asleep
//   HID_BOUND  - the OS sent us an LED report, proving its keyboard driver is
//                actually talking to us rather than merely having enumerated us
#define STF_USB_READY  0x01
#define STF_HOST_AWAKE 0x02
#define STF_HID_BOUND  0x04
// A computer is subscribed to the BLE keyboard service, i.e. the board is
// usable as a Bluetooth keyboard with the USB port supplying only power.
#define STF_BLE_HOST   0x08
#define STF_TARGET_BLE 0x10   // the board is currently typing over Bluetooth

#define BMB_MAX_TEXT 8192   // staging buffer bytes; longer messages are rejected
