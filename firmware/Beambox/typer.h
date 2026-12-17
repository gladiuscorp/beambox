#pragma once
#include <stdint.h>
#include <stddef.h>

class NimBLECharacteristic;

// Where keystrokes go. USB is a cable to the computer; BLE makes the board a
// Bluetooth keyboard, leaving the USB port for power only.
enum OutputTarget : uint8_t { OUT_USB = 0, OUT_BLE = 1 };

enum HostOS : uint8_t { OS_MAC = 0, OS_WINDOWS = 1, OS_LINUX = 2 };

// The layout the *host* applies to our keycodes. We always send US positions;
// this corrects the handful of characters that sit elsewhere on other layouts.
enum KbdLayout : uint8_t { LAYOUT_US = 0, LAYOUT_UK = 1 };

struct TypeResult {
  uint16_t typed;       // codepoints successfully emitted
  uint16_t dropped;     // codepoints no strategy could produce on this host
  uint16_t keystrokes;  // characters actually sent; what an undo must erase
  bool     hostLost;    // the target stopped accepting keys part way through
};

void typerBegin();
void typerSetOS(HostOS os);
void typerSetDelay(uint8_t ms);

// Types ASCII punctuation as Windows Alt+numpad codes instead of direct
// keycodes. Alt codes are decoded before the keyboard layout is applied, so
// they survive remote sessions that rewrite scancodes (Citrix, RDP).
void typerSetAltCodes(bool on);

// Latest NumLock state from the host's HID LED report. Alt codes need it on.
void typerSetNumLock(bool on);

// One character that cannot be typed on the host's layout is emitted as a
// paste instead. The user primes the clipboard with it once; the board then
// sends Ctrl+V (Cmd+V on macOS), which uses only letter keys and therefore
// survives layouts that mangle punctuation. 0 disables.
void typerSetPasteChar(uint8_t c);

// Types every known keyboard position for '@', each tagged with a letter, so
// the layout the host is actually applying can be identified by reading which
// tag is followed by an @.
void typerProbeAtSign();
void typerProbeQuoteHash();

void typerSetLayout(KbdLayout layout);

void typerSetTarget(OutputTarget target);
OutputTarget typerTarget();

// The BLE HID input-report characteristic, and whether a host is subscribed to
// it — the Bluetooth equivalent of "the USB cable is in a live port".
void typerAttachBle(NimBLECharacteristic* inputReport);
void typerSetBleSubscribed(bool subscribed);
bool typerBleReady();

// True when the currently selected target can actually deliver keystrokes.
bool typerTargetReady();

// Types a UTF-8 buffer over USB HID. Returns counts; never blocks forever.
TypeResult typerWriteUtf8(const uint8_t* buf, size_t len);
void typerPressEnter();

// Erases up to `count` characters with backspaces; returns how many were sent
// (fewer if the computer went away part way).
uint16_t typerBackspace(uint16_t count);
