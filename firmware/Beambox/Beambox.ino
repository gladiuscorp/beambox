// Beambox — ESP32-S3 bridge: BLE peripheral (phone) -> USB HID keyboard (computer).
//
// Board: ESP32-S3 dev board with TWO USB-C ports. Plug the *USB* port (native
// OTG, labelled "USB" not "COM"/"UART") into the computer you want to type on.
// Build with USB Mode = "USB-OTG (TinyUSB)".
//
// Security: the TEXT and CTL characteristics require an encrypted, authenticated
// link. Anything that can write them can type arbitrary keystrokes into your
// computer, so the phone must bond with a passkey first. Do not relax this.

#include <NimBLEDevice.h>
#include <NimBLEHIDDevice.h>
#include <Preferences.h>
#include <Update.h>
#include <USB.h>
#include <USBHIDKeyboard.h>
#include <esp_ota_ops.h>
#include <mbedtls/sha256.h>
#include <mbedtls/pk.h>
#include "protocol.h"
#include "typer.h"
#include "ota_pubkey.h"

// Read back by the apps and by OTA checks; printing it at boot keeps the
// linker from discarding it.
static const char kVersionTag[] = BMB_VERSION_TAG_PREFIX BMB_STR(BMB_FW_VERSION) ";";

// ---- user settings ---------------------------------------------------------
static const char*    kDeviceName = "Beambox";
// How long after boot a *new* phone may bond. Once one phone is bonded and this
// window has closed, other devices are refused even if they know the passkey.
// Re-opening it requires power-cycling the board, which needs physical access.
static const uint32_t kPairingWindowMs = 120000;
static uint32_t gPasskey = 0;
// One phone plus one computer.
static const int kMaxBonds = 2;
// The dev board's BOOT button; see pollBootButton().
static const int      kBootPin     = 0;
static const uint32_t kResetHoldMs = 10000;
// ----------------------------------------------------------------------------

// Standard boot-protocol keyboard, report ID 1. The LED output report is what
// tells us NumLock state over Bluetooth, exactly as it does over USB.
static const uint8_t kHidReportMap[] = {
  0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
  0x85, 0x01,
  0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
  0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
  0x95, 0x01, 0x75, 0x08, 0x81, 0x03,
  0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x95, 0x05, 0x75, 0x01, 0x91, 0x02,
  0x95, 0x01, 0x75, 0x03, 0x91, 0x03,
  0x05, 0x07, 0x19, 0x00, 0x2A, 0xFF, 0x00, 0x15, 0x00, 0x26, 0xFF, 0x00,
  0x95, 0x06, 0x75, 0x08, 0x81, 0x00,
  0xC0,
};

// USBHID is a thin wrapper over shared TinyUSB state; a second instance
// alongside the keyboard is the documented way to query enumeration status.
USBHID HID;
USBHIDKeyboard Keyboard;

static NimBLECharacteristic* gStat = nullptr;
// Protects staging buffer and transaction state shared between NimBLE callbacks
// and loop(). Never hold this across BLE notifications or blocking HID typing.
static portMUX_TYPE gStateMux = portMUX_INITIALIZER_UNLOCKED;
static uint8_t  gBuf[BMB_MAX_TEXT];
static size_t   gLen      = 0;
static bool     gOverflow = false;
static volatile bool gCommit = false;      // set in BLE callback, consumed in loop()
static volatile bool gPressEnter = false;
static bool     gEnterAfter = false;
static uint8_t  gState = ST_IDLE;
static uint16_t gLastTyped = 0;
static uint16_t gUndoable = 0;          // keystrokes the last commit emitted
static volatile bool gUndo = false;
// Erase request from the app, in characters. Driven from loop() like every
// other keyboard action, so the BLE callback never blocks on typing.
static volatile uint16_t gBackspaceReq = 0;
// Only the phone knows it is recording, so it tells us; the other two states
// the board can see for itself.
static volatile bool gListening = false;
// New pairings are accepted until this deadline: kPairingWindowMs after boot,
// or after the BOOT button is pressed. Latched closed once it passes so a
// 49.7-day millis() rollover can never re-open pairing by itself.
static volatile uint32_t gPairingUntil = kPairingWindowMs;
static volatile bool gPairingWindowClosed = false;

// BLE OTA state. Flash writes happen outside gStateMux; NimBLE serializes
// characteristic writes on its own task, and loop() finalizes on gOtaCommit.
static volatile bool gOtaActive = false;
static volatile bool gOtaCommit = false;
static uint32_t gOtaExpected = 0;
static uint32_t gOtaReceived = 0;
static uint8_t  gOtaExpectedSha[32];
static mbedtls_sha256_context gOtaSha;     // whole upload: image + signature trailer
static mbedtls_sha256_context gOtaImgSha;  // image alone, what the signature covers
static uint32_t gOtaImageLen = 0;
static uint8_t  gOtaTrailer[BMB_SIG_TRAILER_LEN];
static uint32_t gRebootAt = 0;

// Finds "BEAMBOX_FW_VERSION=<n>;" in the incoming image (KMP over the stream),
// so an older build can be refused before it is ever booted.
static const char kTagPrefix[] = BMB_VERSION_TAG_PREFIX;
static uint8_t  gTagFail[sizeof(kTagPrefix)];
static uint8_t  gTagMatched = 0;
static bool     gTagInDigits = false;
static bool     gTagDone = false;
static int32_t  gOtaNewVersion = -1;

static void tagScanReset() {
  const size_t n = sizeof(kTagPrefix) - 1;
  gTagFail[0] = 0;
  for (size_t i = 1, k = 0; i < n; i++) {
    while (k && kTagPrefix[i] != kTagPrefix[k]) k = gTagFail[k - 1];
    if (kTagPrefix[i] == kTagPrefix[k]) k++;
    gTagFail[i] = k;
  }
  gTagMatched = 0; gTagInDigits = false; gTagDone = false; gOtaNewVersion = -1;
}

static void tagScan(const uint8_t* p, size_t n) {
  const size_t plen = sizeof(kTagPrefix) - 1;
  for (size_t i = 0; i < n && !gTagDone; i++) {
    const char c = (char)p[i];
    if (gTagInDigits) {
      if (c >= '0' && c <= '9' && gOtaNewVersion < 100000) {
        gOtaNewVersion = (gOtaNewVersion < 0 ? 0 : gOtaNewVersion * 10) + (c - '0');
      } else {
        gTagDone = (c == ';' && gOtaNewVersion >= 0);
        if (!gTagDone) { gOtaNewVersion = -1; gTagInDigits = false; gTagMatched = 0; }
      }
      continue;
    }
    while (gTagMatched && c != kTagPrefix[gTagMatched]) gTagMatched = gTagFail[gTagMatched - 1];
    if (c == kTagPrefix[gTagMatched]) gTagMatched++;
    if (gTagMatched == plen) { gTagInDigits = true; gTagMatched = 0; }
  }
}

// Verifies the trailer's signature over the image digest with the release key.
static bool otaSignatureValid(const uint8_t imageDigest[32]) {
  if (memcmp(gOtaTrailer + 73, BMB_SIG_MAGIC, 7) != 0) return false;
  const uint8_t sigLen = gOtaTrailer[72];
  if (sigLen == 0 || sigLen > 72) return false;
  mbedtls_pk_context pk;
  mbedtls_pk_init(&pk);
  bool ok = mbedtls_pk_parse_public_key(&pk, (const unsigned char*)kOtaPublicKeyPem,
                                        strlen(kOtaPublicKeyPem) + 1) == 0
         && mbedtls_pk_can_do(&pk, MBEDTLS_PK_ECKEY)
         && mbedtls_pk_verify(&pk, MBEDTLS_MD_SHA256, imageDigest, 32,
                              gOtaTrailer, sigLen) == 0;
  mbedtls_pk_free(&pk);
  return ok;
}

static void otaAbortInternal() {
  if (!gOtaActive) return;
  Update.abort();
  mbedtls_sha256_free(&gOtaSha);
  mbedtls_sha256_free(&gOtaImgSha);
  gOtaActive = false;
  gOtaCommit = false;
  gOtaExpected = 0;
  gOtaReceived = 0;
}

static bool isPairingWindowOpen() {
  if (gPairingWindowClosed) return false;
  if ((int32_t)(millis() - gPairingUntil) >= 0) {
    gPairingWindowClosed = true;
    return false;
  }
  return true;
}

// ---- status LED ------------------------------------------------------------
// Driven from its own task rather than loop(): typing blocks for as long as the
// message takes, and a light that freezes mid-blink is worse than none.
//
//   slow red    - the phone is listening to you
//   fast blue   - text arriving from the phone
//   fast green  - the board is typing into the computer
static void notifyStat();

static void ledTask(void*) {
  bool on = false;
  uint32_t lastTypingBeat = 0;
  for (;;) {
    // loop() is busy typing for the whole message, so its heartbeat stops. A
    // status frame every second from here tells the phone "still typing", so
    // it waits instead of timing out and inviting a duplicate send.
    if (gState == ST_TYPING && millis() - lastTypingBeat >= 1000) {
      lastTypingBeat = millis();
      notifyStat();
    }
    uint8_t r = 0, g = 0, b = 0;
    uint32_t halfPeriodMs = 0;

    // Typing outranks everything: it is the only state where keystrokes are
    // actually reaching the computer.
    if (gState == ST_TYPING) {
      g = 180; halfPeriodMs = 60;
    } else if (gState == ST_RECEIVING) {
      b = 180; halfPeriodMs = 60;
    } else if (gListening) {
      r = 180; halfPeriodMs = 500;
    }

    if (halfPeriodMs == 0) {
      if (on) { neopixelWrite(RGB_BUILTIN, 0, 0, 0); on = false; }
      vTaskDelay(pdMS_TO_TICKS(40));
      continue;
    }
    on = !on;
    neopixelWrite(RGB_BUILTIN, on ? r : 0, on ? g : 0, on ? b : 0);
    vTaskDelay(pdMS_TO_TICKS(halfPeriodMs));
  }
}
static volatile bool gHostAwake = true; // cleared while the USB bus is suspended
static volatile bool gHidBound = false; // set once the host sends an LED report
static volatile bool gStatusDirty = true;
static uint16_t gTransaction = 0;
static uint8_t  gResult = RESULT_NONE;

// A public, shared passkey would let any nearby phone pair and type arbitrary
// keystrokes. Each bridge generates its own the first time it boots and keeps
// it in NVS. It is never typed into the computer.
//
// Unsealed (a board you flashed yourself): the passkey is printed on the UART
// port while pairing is open, which the web installer's console shows.
// Sealed (a board that was sold): the seller's provisioning tool read the
// passkey once, recorded it, and sent BEAMBOX-SEAL over UART. From then on the
// board never prints it; the owner got it from the seller. Only erasing the flash
// (physical access plus a cable to the UART port) unseals a board.
static bool gSealed = false;

static bool loadSealed() {
  Preferences prefs;
  // Fail closed: if storage cannot be read we cannot tell a sold board from a
  // fresh one, so behave as sealed and keep the passkey off the serial port.
  if (!prefs.begin("beambox", true)) return true;
  const bool sealed = prefs.getBool("sealed", false);
  prefs.end();
  return sealed;
}

// Seals only if the flag and the passkey both read back from flash, so the
// station never registers a board whose emailed code could change on reboot.
// Returns a short reason on failure, nullptr on success.
static const char* sealBoard(uint32_t passkey) {
  Preferences prefs;
  if (!prefs.begin("beambox", false)) return "storage unavailable";
  const uint32_t stored = prefs.getUInt("passkey", 0);
  if (stored != passkey) { prefs.end(); return "passkey not persisted"; }
  if (prefs.putBool("sealed", true) == 0) { prefs.end(); return "write failed"; }
  prefs.end();
  // Read back through a fresh handle rather than trusting the write call.
  Preferences check;
  if (!check.begin("beambox", true)) return "readback unavailable";
  const bool sealed = check.getBool("sealed", false);
  const uint32_t again = check.getUInt("passkey", 0);
  check.end();
  if (!sealed) return "readback not sealed";
  if (again != passkey) return "passkey readback mismatch";
  gSealed = true;
  return nullptr;
}

static uint32_t loadPasskey(bool& generated, bool forceNew = false) {
  Preferences prefs;
  prefs.begin("beambox", false);
  uint32_t passkey = forceNew ? 0 : prefs.getUInt("passkey", 0);
  generated = false;
  if (passkey < 100000 || passkey > 999999) {
    passkey = 100000 + (esp_random() % 900000);
    if (prefs.putUInt("passkey", passkey) == 0) {
      Serial.println("Beambox warning: passkey could not be saved; it will change on reboot.");
    }
    generated = true;
  }
  prefs.end();
  return passkey;
}

static uint16_t transactionFrom(const NimBLEAttValue& v) {
  if (v.length() < 3) return 0;
  return (uint16_t)v[1] | ((uint16_t)v[2] << 8);
}

static void notifyStat() {
  uint8_t f[9];
  const bool enumerated = HID.ready();
  const bool ble = typerTarget() == OUT_BLE;
  taskENTER_CRITICAL(&gStateMux);
  f[0] = gState;
  f[1] = (enumerated ? STF_USB_READY : 0)
       | (typerBleReady() ? STF_BLE_HOST : 0)
       | (ble ? STF_TARGET_BLE : 0)
       | (enumerated && gHostAwake ? STF_HOST_AWAKE : 0)
       | (enumerated && gHidBound  ? STF_HID_BOUND  : 0);
  f[2] = gLen & 0xFF;        f[3] = (gLen >> 8) & 0xFF;
  f[4] = gUndoable & 0xFF;   f[5] = (gUndoable >> 8) & 0xFF;
  f[6] = gResult;
  f[7] = gTransaction & 0xFF; f[8] = (gTransaction >> 8) & 0xFF;
  taskEXIT_CRITICAL(&gStateMux);
  if (gStat) { gStat->setValue(f, sizeof(f)); gStat->notify(); }
}

// The host's keyboard LED report is the only inbound channel HID gives us. It
// says nothing about focus, but receiving one proves the OS keyboard driver is
// bound and responding rather than the cable merely being live.
static void onKeyboardLed(void*, esp_event_base_t, int32_t, void* data) {
  gHidBound = true;
  // The LED report also carries NumLock, which Alt codes depend on.
  if (data) {
    auto* d = static_cast<arduino_usb_hid_keyboard_event_data_t*>(data);
    typerSetNumLock(d->numlock != 0);
  }
  gStatusDirty = true;
}

static void onUsbEvent(void*, esp_event_base_t, int32_t id, void*) {
  if (id == ARDUINO_USB_STARTED_EVENT) {
    gHostAwake = true; gHidBound = false;
  } else if (id == ARDUINO_USB_STOPPED_EVENT) {
    gHostAwake = false; gHidBound = false;
  } else if (id == ARDUINO_USB_SUSPEND_EVENT) {
    gHostAwake = false; gHidBound = false;
  } else if (id == ARDUINO_USB_RESUME_EVENT) {
    gHostAwake = true;
  }
  // NimBLE notifications are sent from loop(), not the USB event task.
  gStatusDirty = true;
}

class TextCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    const NimBLEAttValue v = c->getValue();
    taskENTER_CRITICAL(&gStateMux);
    if (!gCommit && !gOtaActive) {
      if (gLen + v.length() > BMB_MAX_TEXT) {
        gOverflow = true;
      } else {
        memcpy(gBuf + gLen, v.data(), v.length());
        gLen += v.length();
        gState = ST_RECEIVING;
      }
    }
    taskEXIT_CRITICAL(&gStateMux);
  }
};

class OtaCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    if (!gOtaActive || gOtaCommit) return;
    const NimBLEAttValue v = c->getValue();
    const size_t n = v.length();
    if (n == 0) return;
    if (gOtaReceived + n > gOtaExpected) {
      otaAbortInternal();
      taskENTER_CRITICAL(&gStateMux);
      gState = ST_ERROR; gResult = RESULT_OTA_FAIL;
      taskEXIT_CRITICAL(&gStateMux);
      notifyStat();
      return;
    }
    // Bytes before gOtaImageLen are firmware and go to flash; the rest is the
    // signature trailer, kept in RAM for the check at commit.
    const uint8_t* data = v.data();
    size_t imgPart = 0;
    if (gOtaReceived < gOtaImageLen) {
      imgPart = gOtaImageLen - gOtaReceived;
      if (imgPart > n) imgPart = n;
    }
    size_t written = imgPart ? Update.write(const_cast<uint8_t*>(data), imgPart) : 0;
    if (written != imgPart) {
      otaAbortInternal();
      taskENTER_CRITICAL(&gStateMux);
      gState = ST_ERROR; gResult = RESULT_OTA_FAIL;
      taskEXIT_CRITICAL(&gStateMux);
      notifyStat();
      return;
    }
    if (imgPart) {
      mbedtls_sha256_update(&gOtaImgSha, data, imgPart);
      tagScan(data, imgPart);
    }
    if (n > imgPart) {
      const uint32_t at = gOtaReceived + imgPart - gOtaImageLen;
      memcpy(gOtaTrailer + at, data + imgPart, n - imgPart);
    }
    mbedtls_sha256_update(&gOtaSha, data, n);
    gOtaReceived += n;
  }
};

class CtlCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    const NimBLEAttValue v = c->getValue();
    if (v.length() < 1) return;
    const uint8_t op  = v[0];
    const uint8_t arg = v.length() > 1 ? v[1] : 0;

    // OTA begin/abort call Update.begin()/Update.abort() which touch flash, so
    // handle them outside gStateMux.
    if (op == CTL_OTA_BEGIN) {
      if (v.length() < 37 || gCommit || gUndo || gOtaCommit) {
        taskENTER_CRITICAL(&gStateMux);
        gState = ST_ERROR; gResult = RESULT_BUSY;
        taskEXIT_CRITICAL(&gStateMux);
        notifyStat();
        return;
      }
      otaAbortInternal();
      const uint32_t size = (uint32_t)v[1]
                          | ((uint32_t)v[2] << 8)
                          | ((uint32_t)v[3] << 16)
                          | ((uint32_t)v[4] << 24);
      if (size <= BMB_SIG_TRAILER_LEN || !Update.begin(size - BMB_SIG_TRAILER_LEN, U_FLASH)) {
        taskENTER_CRITICAL(&gStateMux);
        gState = ST_ERROR; gResult = RESULT_OTA_FAIL;
        taskEXIT_CRITICAL(&gStateMux);
        notifyStat();
        return;
      }
      memcpy(gOtaExpectedSha, v.data() + 5, 32);
      mbedtls_sha256_init(&gOtaSha);
      mbedtls_sha256_starts(&gOtaSha, 0);
      mbedtls_sha256_init(&gOtaImgSha);
      mbedtls_sha256_starts(&gOtaImgSha, 0);
      memset(gOtaTrailer, 0, sizeof(gOtaTrailer));
      tagScanReset();
      gOtaImageLen = size - BMB_SIG_TRAILER_LEN;
      gOtaExpected = size;
      gOtaReceived = 0;
      gOtaActive = true;
      taskENTER_CRITICAL(&gStateMux);
      gLen = 0; gOverflow = false;
      gState = ST_RECEIVING; gTransaction = 0; gResult = RESULT_NONE;
      taskEXIT_CRITICAL(&gStateMux);
      notifyStat();
      return;
    }
    if (op == CTL_OTA_ABORT) {
      otaAbortInternal();
      taskENTER_CRITICAL(&gStateMux);
      gState = ST_IDLE; gTransaction = 0; gResult = RESULT_NONE;
      taskEXIT_CRITICAL(&gStateMux);
      notifyStat();
      return;
    }

    bool deferNotify = false;
    taskENTER_CRITICAL(&gStateMux);
    switch (op) {
      case CTL_OTA_COMMIT:
        gTransaction = transactionFrom(v);
        if (gTransaction == 0 || !gOtaActive || gOtaCommit) {
          gState = ST_ERROR; gResult = RESULT_OTA_FAIL; break;
        }
        gResult = RESULT_NONE;
        gOtaCommit = true;
        deferNotify = true;
        break;
      case CTL_BEGIN:
        if (gCommit || gUndo) { gState = ST_ERROR; gResult = RESULT_BUSY; break; }
        gLen = 0; gOverflow = false; gState = ST_RECEIVING;
        gTransaction = 0; gResult = RESULT_NONE;
        break;
      case CTL_ABORT:
        if (gCommit || gUndo) { gState = ST_ERROR; gResult = RESULT_BUSY; break; }
        gLen = 0; gOverflow = false; gState = ST_IDLE;
        gTransaction = 0; gResult = RESULT_NONE;
        break;
      case CTL_COMMIT:
        gTransaction = transactionFrom(v);
        if (gTransaction == 0 || gCommit || gUndo) {
          gState = ST_ERROR; gResult = RESULT_BUSY; break;
        }
        if (gOverflow) {
          gState = ST_ERROR; gResult = RESULT_OVERFLOW;
          gLen = 0; gOverflow = false; break;
        }
        gResult = RESULT_NONE;
        gPressEnter = gEnterAfter;
        gCommit = true;                        // loop() does the actual typing
        deferNotify = true;                    // loop() will notify
        break;
      case CTL_SET_OS:    typerSetOS((HostOS)(arg > 2 ? 0 : arg)); break;
      case CTL_SET_DELAY: typerSetDelay(arg);                      break;
      case CTL_SET_ENTER: gEnterAfter = (arg != 0);                break;
      case CTL_PING:      break;
      case CTL_SET_ALT:   typerSetAltCodes(arg != 0);              break;
      case CTL_SET_PASTE:  typerSetPasteChar(arg);                 break;
      case CTL_SET_LAYOUT: typerSetLayout(arg ? LAYOUT_UK : LAYOUT_US); break;
      case CTL_LISTENING: gListening = (arg != 0);                 break;
      case CTL_BACKSPACE: {
        if (v.length() < 3) break;
        const uint16_t n = (uint16_t)v[1] | ((uint16_t)v[2] << 8);
        if (n) {
          const uint32_t sum = (uint32_t)gBackspaceReq + n;
          gBackspaceReq = sum > 0xFFFF ? 0xFFFF : (uint16_t)sum;
        }
        break;
      }
      case CTL_SET_TARGET:
        typerSetTarget(arg ? OUT_BLE : OUT_USB);
        break;
      case CTL_UNDO:
        gTransaction = transactionFrom(v);
        if (gTransaction == 0 || gCommit || gUndo) {
          gState = ST_ERROR; gResult = RESULT_BUSY; break;
        }
        if (gUndoable == 0) {
          gState = ST_ERROR; gResult = RESULT_NOTHING; break;
        }
        gResult = RESULT_NONE;
        gUndo = true;                      // loop() drives the keyboard
        deferNotify = true;
        break;
    }
    taskEXIT_CRITICAL(&gStateMux);
    if (!deferNotify) notifyStat();
  }
};

// A computer subscribing to the keyboard input report is the Bluetooth
// equivalent of a USB cable being plugged into a live port.
// The board notifies status on connect, but a central subscribes only after it
// has discovered services — so that first frame is sent before anyone is
// listening and is simply lost. Without another trigger the app waits forever
// for a status it will never receive, which is what "verifying firmware
// protocol" is. Send a fresh frame the moment someone actually subscribes.
class StatCB : public NimBLECharacteristicCallbacks {
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo&, uint16_t subValue) override {
    if (subValue != 0) gStatusDirty = true;
  }
};

class KbdInCB : public NimBLECharacteristicCallbacks {
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo&, uint16_t subValue) override {
    typerSetBleSubscribed(subValue != 0);
    gStatusDirty = true;
  }
};

// The host's LED report arrives here over Bluetooth instead of USB.
class KbdOutCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    const NimBLEAttValue v = c->getValue();
    if (v.length() >= 1) typerSetNumLock((v[0] & 0x01) != 0);
    gHidBound = true;
    gStatusDirty = true;
  }
};

// Android forces the device class to "keyboard" on connect to any peer that
// advertises the HID service (0x1812). For a keyboard it ignores our display-only
// passkey, invents a random PIN for the user to type *on the board*, and pairing
// can never succeed. So the HID service is only advertised once something has
// bonded (the phone pairs first); the computer then finds the keyboard as usual.
static bool gHidAdvertised = false;
static void advertiseHidIfBonded() {
  if (gHidAdvertised || NimBLEDevice::getNumBonds() == 0) return;
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  const bool wasAdvertising = adv->isAdvertising();
  if (wasAdvertising) adv->stop();
  adv->addServiceUUID(NimBLEUUID((uint16_t)0x1812));
  gHidAdvertised = true;
  if (wasAdvertising) adv->start();
}

class ServerCB : public NimBLEServerCallbacks {
  void onAuthenticationComplete(NimBLEConnInfo& connInfo) override {
    if (connInfo.isBonded()) advertiseHidIfBonded();
  }
  void onConnect(NimBLEServer* server, NimBLEConnInfo& connInfo) override {
    // The passkey proves whoever is pairing knows the secret, but on its own it
    // does not stop a *second* device bonding later. Once a phone is bonded and
    // the boot pairing window has closed, refuse everyone else outright.
    const bool known = NimBLEDevice::isBonded(connInfo.getIdAddress()) ||
                       NimBLEDevice::isBonded(connInfo.getAddress());
    // Two bonds are legitimate now: the phone that sends text, and the computer
    // being typed into over Bluetooth.
    if (!known && NimBLEDevice::getNumBonds() >= kMaxBonds && !isPairingWindowOpen()) {
      Serial.printf("Refused unknown device %s (pairing window closed)\n",
                    connInfo.getAddress().toString().c_str());
      server->disconnect(connInfo);
      return;
    }
    taskENTER_CRITICAL(&gStateMux);
    if (!gCommit && !gUndo) { gLen = 0; gState = ST_IDLE; }
    taskEXIT_CRITICAL(&gStateMux);
    gStatusDirty = true;

    // A peripheral stops advertising the moment it accepts a connection. This
    // board deliberately serves two peers — the phone sending text and the
    // computer receiving keystrokes over Bluetooth — so advertising has to
    // resume, or whichever connects second can never find it.
    if (server->getConnectedCount() < kMaxBonds) {
      NimBLEDevice::startAdvertising();
    }
  }
  void onDisconnect(NimBLEServer*, NimBLEConnInfo&, int) override {
    // Abort any half-written OTA transfer so the running firmware stays intact.
    if (gOtaActive && !gOtaCommit) otaAbortInternal();
    // A COMMIT is an exactly-once instruction: once accepted, finish typing
    // even if the radio drops. Otherwise discard an incomplete transfer.
    taskENTER_CRITICAL(&gStateMux);
    if (!gCommit && !gUndo && !gOtaCommit) { gLen = 0; gState = ST_IDLE; }
    taskEXIT_CRITICAL(&gStateMux);
    gListening = false;
    NimBLEDevice::startAdvertising();
  }
  // Negotiate a large MTU so a paragraph moves in a handful of writes.
  void onMTUChange(uint16_t, NimBLEConnInfo&) override {}
};

void setup() {
  Serial.begin(115200);
  bool generatedPasskey;
  const uint32_t passkey = loadPasskey(generatedPasskey);
  gPasskey = passkey;
  gSealed = loadSealed();
  Serial.printf("\n%s\n", kVersionTag);
  if (gSealed) {
    Serial.println("Beambox sealed: the pairing passkey is in the owner's order email.");
  } else {
    Serial.printf("Beambox BLE pairing passkey: %06lu\n", (unsigned long)passkey);
  }
  pinMode(kBootPin, INPUT_PULLUP);

  Keyboard.begin();
  Keyboard.onEvent(ARDUINO_USB_HID_KEYBOARD_LED_EVENT, onKeyboardLed);
  USB.onEvent(ARDUINO_USB_STARTED_EVENT, onUsbEvent);
  USB.onEvent(ARDUINO_USB_STOPPED_EVENT, onUsbEvent);
  USB.onEvent(ARDUINO_USB_SUSPEND_EVENT, onUsbEvent);
  USB.onEvent(ARDUINO_USB_RESUME_EVENT, onUsbEvent);
  USB.begin();
  typerBegin();

  NimBLEDevice::init(kDeviceName);
  // BLE initialized cleanly; mark this OTA slot valid so rollback won't revert it.
  esp_ota_mark_app_valid_cancel_rollback();
  // The first upgraded boot invalidates bonds made with the former public
  // passkey. Subsequent boots retain both the private passkey and valid bonds.
  if (generatedPasskey) NimBLEDevice::deleteAllBonds();
  NimBLEDevice::setPower(3);
  NimBLEDevice::setMTU(517);

  // Bonded + MITM (passkey) + LE Secure Connections.
  NimBLEDevice::setSecurityAuth(true, true, true);
  NimBLEDevice::setSecurityPasskey(passkey);
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);

  Serial.printf("Bonded devices: %d. New pairings accepted for %lus after boot.\n",
                NimBLEDevice::getNumBonds(), (unsigned long)(kPairingWindowMs / 1000));

  xTaskCreate(ledTask, "led", 2048, nullptr, 1, nullptr);

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCB());

  NimBLEService* svc = server->createService(BMB_SERVICE_UUID);

  NimBLECharacteristic* text = svc->createCharacteristic(
      BMB_TEXT_UUID,
      NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR | NIMBLE_PROPERTY::WRITE_AUTHEN);
  text->setCallbacks(new TextCB());

  NimBLECharacteristic* ctl = svc->createCharacteristic(
      BMB_CTL_UUID,
      NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_AUTHEN);
  ctl->setCallbacks(new CtlCB());

  gStat = svc->createCharacteristic(
      BMB_STAT_UUID,
      NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY | NIMBLE_PROPERTY::READ_AUTHEN);
  gStat->setCallbacks(new StatCB());

  NimBLECharacteristic* ota = svc->createCharacteristic(
      BMB_OTA_UUID,
      NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_AUTHEN);
  ota->setCallbacks(new OtaCB());

  NimBLECharacteristic* fwver = svc->createCharacteristic(
      BMB_FWVER_UUID,
      NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::READ_AUTHEN);
  char verBuf[16];
  snprintf(verBuf, sizeof(verBuf), "%d", BMB_FW_VERSION);
  fwver->setValue(verBuf);

  svc->start();

  // Bluetooth keyboard face. Advertised alongside the Beambox service, so one
  // device serves the phone (text in) and the computer (keystrokes out).
  NimBLEHIDDevice* hid = new NimBLEHIDDevice(server);
  hid->setManufacturer("Beambox");
  hid->setPnp(0x02, 0x303A, 0x4001, 0x0110);
  hid->setHidInfo(0x00, 0x01);
  hid->setReportMap(const_cast<uint8_t*>(kHidReportMap), sizeof(kHidReportMap));
  hid->setBatteryLevel(100);

  NimBLECharacteristic* kbdIn = hid->getInputReport(1);
  kbdIn->setCallbacks(new KbdInCB());
  typerAttachBle(kbdIn);
  if (NimBLECharacteristic* kbdOut = hid->getOutputReport(1)) {
    kbdOut->setCallbacks(new KbdOutCB());
  }
  hid->getHidService()->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->setName(kDeviceName);
  // Generic HID, not 0x03C1 (keyboard). Android treats a keyboard-appearance
  // peer as able to type: it invents its own random PIN for the user to type
  // *on the board*, ignores our display-only passkey, and pairing always fails.
  // Hosts still find the keyboard through the HID service and report map.
  adv->setAppearance(0x03C0);
  adv->addServiceUUID(BMB_SERVICE_UUID);
  adv->enableScanResponse(true);
  advertiseHidIfBonded();
  adv->start();
}

// Serial commands, for diagnosing host keyboard behaviour without involving the
// phone: 'p' types the '@' probe wherever the host's focus currently is.
static void pollSerialCommands() {
  static char line[24];
  static size_t lineLen = 0;
  while (Serial.available()) {
    const int c = Serial.read();
    // Whole-line commands, sent by a seller's provisioning tool.
    if (c == '\n' || c == '\r') {
      line[lineLen] = 0;
      if (strcmp(line, "BEAMBOX-SEAL") == 0) {
        // Machine-readable replies for a seller's provisioning tool. It reboots the
        // board afterwards and checks the boot banner before registering it.
        const char* why = sealBoard(gPasskey);
        if (why) Serial.printf("BEAMBOX-SEAL-FAILED %s\n", why);
        else Serial.println("BEAMBOX-SEAL-OK");
      } else if (strcmp(line, "BEAMBOX-REBOOT") == 0) {
        Serial.println("BEAMBOX-REBOOTING");
        Serial.flush();
        delay(50);
        ESP.restart();
      }
      lineLen = 0;
      continue;
    }
    if (lineLen < sizeof(line) - 1) line[lineLen++] = (char)c; else lineLen = 0;
    if (c == 'u' || c == 's') {
      // Types the characters that move between US and UK layouts, under the
      // chosen layout, so the remap can be verified without the phone.
      const bool uk = (c == 'u');
      typerSetLayout(uk ? LAYOUT_UK : LAYOUT_US);
      Serial.printf("Typing %s test in 3s — focus the target window.\n", uk ? "UK" : "US");
      delay(3000);
      if (typerTargetReady()) {
        const char* probe = uk ? "UK: @ \" # ~ \\ | " : "US: @ \" # ~ \\ | ";
        typerWriteUtf8((const uint8_t*)probe, strlen(probe));
      } else {
        Serial.println("No host ready; nothing typed.");
      }
      Serial.println("Done.");
      continue;
    }
    if (c == 'l') {
      // Demonstrates each LED state for 4s, so the colours can be checked
      // without the phone: red = listening, blue = receiving, green = typing.
      Serial.println("LED: slow red (listening)");
      gListening = true;  delay(4000); gListening = false;
      Serial.println("LED: fast blue (receiving)");
      gState = ST_RECEIVING; delay(4000);
      Serial.println("LED: fast green (typing)");
      gState = ST_TYPING;    delay(4000);
      gState = ST_IDLE;
      Serial.println("LED: off (idle)");
      continue;
    }
    if (c == 'q') {
      Serial.println("Probing quote/hash positions in 3s — focus the target window.");
      delay(3000);
      if (typerTargetReady()) typerProbeQuoteHash();
      Serial.println("Done. Report which letters are followed by a quote or hash.");
      continue;
    }
    if (c == 'p' || c == 'P') {
      Serial.println("Probing '@' positions — focus the target window now.");
      delay(3000);
      if (typerTargetReady()) typerProbeAtSign();
      else Serial.println("No host ready; nothing typed.");
      Serial.println("Probe done. Report which letter is followed by @.");
    }
  }
}

// ---- BOOT button ------------------------------------------------------------
// Every ESP32-S3 dev board has one (GPIO0). After boot it is an ordinary input,
// and pressing it needs the board in your hand, which is the whole point:
//
//   press        - accepts new phones for another 2 minutes. Nothing is typed:
//                  an accidental press must never put the passkey on screen.
//   hold 10 s    - forgets every paired phone and computer, then restarts.
//                  A sealed board keeps its passkey, so the code in the
//                  owner's email still works. An unsealed board you flashed
//                  yourself also makes a new passkey (shown on its UART port).

static void pollBootButton() {
  static bool     wasDown = false;
  static uint32_t downAt = 0;
  static bool     resetDone = false;
  const bool down = digitalRead(kBootPin) == LOW;
  const uint32_t now = millis();

  if (down && !wasDown) { downAt = now; resetDone = false; }
  if (down && !resetDone && now - downAt >= kResetHoldMs) {
    resetDone = true;
    Serial.println("BOOT held: forgetting all paired devices.");
    if (!gSealed) {
      bool generated;
      loadPasskey(generated, /*forceNew=*/true);
    }
    NimBLEDevice::deleteAllBonds();
    // White blink so the holder knows to let go.
    for (int i = 0; i < 6; i++) {
      neopixelWrite(RGB_BUILTIN, (i & 1) ? 0 : 120, (i & 1) ? 0 : 120, (i & 1) ? 0 : 120);
      delay(150);
    }
    ESP.restart();
  }
  if (!down && wasDown && !resetDone && now - downAt >= 50 && now - downAt < kResetHoldMs) {
    gPairingUntil = now + kPairingWindowMs;
    gPairingWindowClosed = false;
    Serial.printf("Pairing open for %lus.\n", (unsigned long)(kPairingWindowMs / 1000));
    gStatusDirty = true;
  }
  wasDown = down;
}

void loop() {
  pollSerialCommands();
  pollBootButton();

  // Advertising watchdog. A peripheral stops advertising when it accepts a
  // connection, and restarting it from the disconnect callback alone is fragile:
  // an ungraceful drop, a supervision timeout, or a second peer connecting can
  // all leave the board invisible with no way back. Re-asserting it here means
  // "cannot find the bridge" can never be a stuck advertising state.
  // A periodic frame means no single lost notify can strand the app in a
  // "waiting for status" state.
  static uint32_t lastHeartbeat = 0;
  if (millis() - lastHeartbeat > 3000) {
    lastHeartbeat = millis();
    NimBLEServer* hbSrv = NimBLEDevice::getServer();
    if (hbSrv && hbSrv->getConnectedCount() > 0) gStatusDirty = true;
  }

  static uint32_t lastAdvCheck = 0;
  if (millis() - lastAdvCheck > 2000) {
    lastAdvCheck = millis();
    NimBLEServer* srv = NimBLEDevice::getServer();
    if (srv && srv->getConnectedCount() < kMaxBonds) {
      NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
      if (adv && !adv->isAdvertising()) {
        Serial.println("advertising had stopped; restarting");
        adv->start();
      }
    }
  }

  // Reprint the passkey while new pairings are still accepted. It is printed
  // once in setup(), which is lost if no serial monitor was attached yet — and
  // without it there is no way to complete the first pairing.
  static uint32_t lastPasskeyPrint = 0;
  if (!gSealed && isPairingWindowOpen() && millis() - lastPasskeyPrint > 3000) {
    lastPasskeyPrint = millis();
    Serial.printf("Beambox pairing passkey: %06lu  (%lus left to pair)\n",
                  (unsigned long)gPasskey,
                  (unsigned long)((gPairingUntil - millis()) / 1000));
  }

  static bool lastUsbReady = false;
  const bool usbReady = HID.ready();
  if (usbReady != lastUsbReady) {
    lastUsbReady = usbReady;
    if (!usbReady) gHidBound = false;
    gStatusDirty = true;
  }

  bool doCommit = false;
  size_t commitLen = 0;
  bool commitEnter = false;
  taskENTER_CRITICAL(&gStateMux);
  if (gCommit) {
    doCommit = true;
    commitLen = gLen;
    commitEnter = gPressEnter;
    gState = ST_TYPING;
  }
  taskEXIT_CRITICAL(&gStateMux);

  if (doCommit) {
    notifyStat();

    // Give the host a moment: if the user just tapped Send, the foreground app
    // may still be settling. Also guards against typing before enumeration.
    TypeResult r{0, 0, 0};
    const bool ready = typerTargetReady();
    if (ready) {
      r = typerWriteUtf8(gBuf, commitLen);
      // Never submit text that did not arrive whole: a lost host or a dropped
      // character means the field holds something other than what was approved.
      if (commitEnter && !r.hostLost && !r.dropped) { typerPressEnter(); r.keystrokes++; }
    }

    taskENTER_CRITICAL(&gStateMux);
    if (ready) {
      gLastTyped = r.typed;
      gUndoable = r.keystrokes;
      gResult = r.hostLost ? RESULT_HOST_LOST : (r.dropped ? RESULT_DROPPED : RESULT_OK);
      gState = (r.hostLost || r.dropped) ? ST_ERROR : ST_IDLE;
    } else {
      gState = ST_ERROR;      // no host ready — nothing was typed
      gResult = RESULT_NO_USB;
      gLastTyped = 0;
      gUndoable = 0;
    }
    gLen = 0;
    gCommit = false;
    gPressEnter = false;
    taskEXIT_CRITICAL(&gStateMux);
    notifyStat();
  }

  uint16_t backspaceCount = 0;
  taskENTER_CRITICAL(&gStateMux);
  if (gBackspaceReq) {
    backspaceCount = gBackspaceReq;
    gBackspaceReq = 0;
    gState = ST_TYPING;
  }
  taskEXIT_CRITICAL(&gStateMux);

  if (backspaceCount) {
    notifyStat();
    if (typerTargetReady()) typerBackspace(backspaceCount);
    taskENTER_CRITICAL(&gStateMux);
    // What the app erased is no longer part of the last commit.
    gUndoable = (backspaceCount >= gUndoable) ? 0 : (uint16_t)(gUndoable - backspaceCount);
    gState = ST_IDLE;
    taskEXIT_CRITICAL(&gStateMux);
    notifyStat();
  }

  bool doUndo = false;
  uint16_t undoCount = 0;
  taskENTER_CRITICAL(&gStateMux);
  if (gUndo) {
    doUndo = true;
    undoCount = gUndoable;
    gState = ST_TYPING;
  }
  taskEXIT_CRITICAL(&gStateMux);

  if (doUndo) {
    notifyStat();
    const uint16_t erased = typerTargetReady() ? typerBackspace(undoCount) : 0;
    const bool ready = erased == undoCount;
    taskENTER_CRITICAL(&gStateMux);
    gUndoable = (uint16_t)(undoCount - erased);
    if (ready) {
      gUndoable = 0;            // an undo is not itself undoable
      gResult = RESULT_OK;
      gState = ST_IDLE;
    } else {
      // Keep the count so the user can retry after reconnecting.
      gResult = RESULT_NO_USB;
      gState = ST_ERROR;
    }
    gUndo = false;
    taskEXIT_CRITICAL(&gStateMux);
    notifyStat();
  }

  if (gOtaCommit) {
    uint8_t digest[32];
    bool ok = false;
    uint8_t failResult = RESULT_OTA_FAIL;
    if (gOtaActive && gOtaReceived == gOtaExpected) {
      uint8_t imageDigest[32];
      mbedtls_sha256_finish(&gOtaSha, digest);
      mbedtls_sha256_finish(&gOtaImgSha, imageDigest);
      if (memcmp(digest, gOtaExpectedSha, 32) != 0) {
        failResult = RESULT_OTA_HASH;
        Update.abort();
      } else if (!otaSignatureValid(imageDigest)) {
        // Anything that can write the OTA characteristic still cannot install
        // firmware that was not signed with the Beambox release key.
        failResult = RESULT_OTA_SIG;
        Update.abort();
      } else if (!gTagDone || gOtaNewVersion < BMB_FW_VERSION) {
        // No downgrades: an old image could bring back fixed weaknesses.
        failResult = RESULT_OTA_OLD;
        Update.abort();
      } else if (Update.end(true)) {
        ok = true;
      } else {
        Update.abort();
      }
      mbedtls_sha256_free(&gOtaSha);
      mbedtls_sha256_free(&gOtaImgSha);
    } else {
      otaAbortInternal();
    }
    gOtaActive = false;
    gOtaCommit = false;
    gOtaExpected = 0;
    gOtaReceived = 0;

    taskENTER_CRITICAL(&gStateMux);
    if (ok) {
      gResult = RESULT_OK;
      gState = ST_IDLE;
    } else {
      gResult = failResult;
      gState = ST_ERROR;
    }
    taskEXIT_CRITICAL(&gStateMux);
    notifyStat();
    if (ok) {
      // Give the BLE notification a moment to reach Android before rebooting.
      gRebootAt = millis() + 400;
    }
  }

  if (gRebootAt != 0 && (int32_t)(millis() - gRebootAt) >= 0) {
    ESP.restart();
  }

  if (gStatusDirty) {
    gStatusDirty = false;
    notifyStat();
  }

  delay(5);
}
