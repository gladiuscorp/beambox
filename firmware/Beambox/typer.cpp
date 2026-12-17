#include "typer.h"
#include <Arduino.h>
#include <USBHIDKeyboard.h>
#include <NimBLEDevice.h>

extern USBHIDKeyboard Keyboard;

// HID usage IDs and modifier bits. Emitting raw reports rather than going
// through USBHIDKeyboard's helpers is what lets USB and BLE share every bit of
// logic below — layout lookup, Shift staging, Alt codes and all.
static const uint8_t MOD_SHIFT = 0x02;   // Left Shift
static const uint8_t MOD_ALT   = 0x04;   // Left Alt
static const uint8_t MOD_ALTGR = 0x40;   // Right Alt
static const uint8_t KC_ENTER     = 0x28;
static const uint8_t KC_BACKSPACE = 0x2A;
static const uint8_t KC_TAB       = 0x2B;
static const uint8_t KC_NUMLOCK   = 0x53;
static const uint8_t KC_KP1       = 0x59;   // keypad 1..9 run 0x59..0x61
static const uint8_t KC_KP0       = 0x62;
static const uint8_t KC_RIGHT     = 0x4F;
static const uint8_t KC_LEFT      = 0x50;
static const uint8_t KC_DOWN      = 0x51;
static const uint8_t KC_UP        = 0x52;

static OutputTarget gTarget = OUT_USB;
static NimBLECharacteristic* gBleInput = nullptr;
static bool gBleSubscribed = false;

void typerSetTarget(OutputTarget t) { gTarget = t; }
OutputTarget typerTarget() { return gTarget; }
void typerAttachBle(NimBLECharacteristic* c) { gBleInput = c; }
void typerSetBleSubscribed(bool on) { gBleSubscribed = on; }
bool typerBleReady() { return gBleInput != nullptr && gBleSubscribed; }

bool typerTargetReady() {
  extern USBHID HID;
  return gTarget == OUT_BLE ? typerBleReady() : HID.ready();
}

// One 8-byte boot-style keyboard report, to whichever transport is selected.
static void rawReport(uint8_t mods, uint8_t key) {
  if (gTarget == OUT_BLE) {
    if (!gBleInput) return;
    uint8_t rpt[8] = {mods, 0, key, 0, 0, 0, 0, 0};
    gBleInput->setValue(rpt, sizeof(rpt));
    gBleInput->notify();
  } else {
    KeyReport kr;
    kr.modifiers = mods;
    kr.reserved = 0;
    kr.keys[0] = key;
    for (int i = 1; i < 6; i++) kr.keys[i] = 0;
    Keyboard.sendReport(&kr);
  }
}

// Presses one key, with any modifier landing in its own report first. Real
// keyboards do this, and remote-desktop clients that rebuild modifier state
// from their event stream drop the character when they do not.
static void emitKey(uint8_t keycode, uint8_t mods, uint8_t holdMs) {
  if (mods) { rawReport(mods, 0); delay(holdMs); }
  rawReport(mods, keycode);
  delay(holdMs);
  rawReport(0, 0);
}

static HostOS gOS = OS_MAC;
static uint8_t gDelay = 6;
static bool gAltCodes = false;
static bool gNumLock = false;
static uint8_t gPasteChar = 0;
static KbdLayout gLayout = LAYOUT_US;

void typerBegin() {}
void typerSetOS(HostOS os) { gOS = os; }
void typerSetDelay(uint8_t ms) { gDelay = ms > 50 ? 50 : ms; }
void typerSetAltCodes(bool on) { gAltCodes = on; }
void typerSetNumLock(bool on) { gNumLock = on; }
void typerSetPasteChar(uint8_t c) { gPasteChar = c; }
void typerSetLayout(KbdLayout l) { gLayout = l; }

// A physical keyboard presses Shift several milliseconds before the key it
// modifies. USBHIDKeyboard packs both into a single HID report, which local
// hosts accept but remote-desktop protocols frequently do not: they rebuild
// modifier state from their own event stream and drop the pairing when it
// arrives in one frame. The symptom is shifted characters vanishing entirely
// ('@', '!', parentheses) while unshifted letters pass through fine.
static const uint8_t kShiftFlag = 0x80;   // SHIFT bit in the layout tables

static bool writeAscii(uint8_t c);

static inline void tick() { if (gDelay) delay(gDelay); else delayMicroseconds(800); }

// Emits one ASCII character, staging Shift into its own report first when the
// character needs it, so a remote host sees a human-shaped key sequence.
// Characters that sit on different keys under a British layout than the US one
// the ascii map assumes. Confirmed against a live host: '@' is Shift+apostrophe,
// not Shift+2.
struct LayoutOverride { char ch; uint8_t keycode; uint8_t mods; };
// Verified against the live host: '@' and '~' confirmed correct. On a macOS
// British layout the key beside left Shift is section/plus-minus, not backslash,
// so mapping '\\' and '|' there produced garbage; keycode 0 means "cannot be
// typed on this layout", which drops the character rather than emitting a wrong
// one. '"' and '#' are mapped to positions that produce nothing here — still
// wrong, but silent, and far better than '"' falling back to the US table where
// it would emit '@'.
static const LayoutOverride kUkOverrides[] = {
  {'@',  0x34, MOD_SHIFT},   // confirmed
  {'~',  0x32, MOD_SHIFT},   // confirmed
  {'"',  0x1F, MOD_SHIFT},
  {'#',  0x32, 0},
  {'\\', 0x00, 0},           // unresolved on this layout
  {'|',  0x00, 0},
};

// Returns true and fills the pair when the active layout moves this character.
static bool layoutOverride(uint8_t c, uint8_t& keycode, uint8_t& mods) {
  if (gLayout != LAYOUT_UK) return false;
  for (const LayoutOverride& o : kUkOverrides) {
    if ((uint8_t)o.ch == c) { keycode = o.keycode; mods = o.mods; return true; }
  }
  return false;
}

// Returns false when the character has no key on this layout, so the caller
// can report it as dropped instead of the text silently losing it.
static bool writeAscii(uint8_t c) {
  uint8_t okey, omods;
  if (layoutOverride(c, okey, omods)) {
    // Keycode 0 marks a character with no known position on this layout.
    if (okey == 0) return false;
    emitKey(okey, omods, gDelay > 8 ? gDelay : 8);
    return true;
  }
  const uint8_t entry = KeyboardLayout_en_US[c];
  const uint8_t keycode = entry & 0x3F;
  if (!keycode) return false;                 // not typable on this layout
  uint8_t mods = 0;
  if (entry & kShiftFlag) mods |= MOD_SHIFT;
  if (entry & 0x40)       mods |= MOD_ALTGR;
  emitKey(keycode, mods, gDelay > 8 ? gDelay : 8);
  return true;
}

// ---------------------------------------------------------------------------
// UTF-8 decode
// ---------------------------------------------------------------------------
// Returns bytes consumed, writes codepoint to *out. On malformed input consumes
// one byte and yields U+FFFD so a bad chunk can never desync the whole message.
static size_t utf8Next(const uint8_t* p, size_t remain, uint32_t* out) {
  uint8_t c = p[0];
  if (c < 0x80) { *out = c; return 1; }
  size_t need; uint32_t cp;
  if ((c & 0xE0) == 0xC0)      { need = 2; cp = c & 0x1F; }
  else if ((c & 0xF0) == 0xE0) { need = 3; cp = c & 0x0F; }
  else if ((c & 0xF8) == 0xF0) { need = 4; cp = c & 0x07; }
  else { *out = 0xFFFD; return 1; }
  if (remain < need) { *out = 0xFFFD; return 1; }
  for (size_t i = 1; i < need; i++) {
    if ((p[i] & 0xC0) != 0x80) { *out = 0xFFFD; return 1; }
    cp = (cp << 6) | (p[i] & 0x3F);
  }
  *out = cp;
  return need;
}

// ---------------------------------------------------------------------------
// Transliteration
// ---------------------------------------------------------------------------
// Whisper emits typographic punctuation constantly (curly quotes, em dashes,
// ellipses) and occasional accented words. None of these exist as keycodes on a
// US layout, so map them to ASCII that a human would have typed anyway. This is
// the primary strategy on every host — the Unicode escapes below are a fallback.
// Returns an ASCII replacement string, or nullptr if there is no sensible one.
static const char* translit(uint32_t cp) {
  switch (cp) {
    case 0x2018: case 0x2019: case 0x201B: case 0x2032: return "'";
    case 0x201C: case 0x201D: case 0x201F: case 0x2033: return "\"";
    case 0x2013: return "-";      // en dash
    case 0x2014: return "--";     // em dash
    case 0x2015: return "--";
    case 0x2026: return "...";    // ellipsis
    case 0x00A0: case 0x2007: case 0x202F: case 0x2009: return " ";
    case 0x2022: return "*";      // bullet
    case 0x00B7: return ".";
    case 0x2192: return "->";
    case 0x2190: return "<-";
    case 0x00D7: return "x";
    case 0x00F7: return "/";
    case 0x2260: return "!=";
    case 0x2264: return "<=";
    case 0x2265: return ">=";
    case 0x00BD: return "1/2";
    case 0x00BC: return "1/4";
    case 0x00BE: return "3/4";
    case 0x2122: return "(TM)";
    case 0x00A9: return "(C)";
    case 0x00AE: return "(R)";
    case 0x20AC: return "EUR";
    case 0x00A3: return "GBP";
    case 0x00A5: return "JPY";
    // Latin-1 / Latin Extended-A: strip the diacritic rather than drop the word.
    case 0x00E0: case 0x00E1: case 0x00E2: case 0x00E3: case 0x00E4: case 0x00E5:
    case 0x0101: case 0x0103: case 0x0105: return "a";
    case 0x00C0: case 0x00C1: case 0x00C2: case 0x00C3: case 0x00C4: case 0x00C5:
    case 0x0100: case 0x0102: case 0x0104: return "A";
    case 0x00E7: case 0x0107: case 0x0109: case 0x010D: return "c";
    case 0x00C7: case 0x0106: case 0x0108: case 0x010C: return "C";
    case 0x00E8: case 0x00E9: case 0x00EA: case 0x00EB:
    case 0x0113: case 0x0117: case 0x011B: case 0x0119: return "e";
    case 0x00C8: case 0x00C9: case 0x00CA: case 0x00CB:
    case 0x0112: case 0x0116: case 0x011A: case 0x0118: return "E";
    case 0x00EC: case 0x00ED: case 0x00EE: case 0x00EF: case 0x012B: return "i";
    case 0x00CC: case 0x00CD: case 0x00CE: case 0x00CF: case 0x012A: return "I";
    case 0x00F1: case 0x0144: case 0x0148: return "n";
    case 0x00D1: case 0x0143: case 0x0147: return "N";
    case 0x00F2: case 0x00F3: case 0x00F4: case 0x00F5: case 0x00F6:
    case 0x014D: case 0x0151: return "o";
    case 0x00D2: case 0x00D3: case 0x00D4: case 0x00D5: case 0x00D6:
    case 0x014C: case 0x0150: return "O";
    case 0x00F9: case 0x00FA: case 0x00FB: case 0x00FC: case 0x016B: case 0x016F: return "u";
    case 0x00D9: case 0x00DA: case 0x00DB: case 0x00DC: case 0x016A: case 0x016E: return "U";
    case 0x00FD: case 0x00FF: return "y";
    case 0x015B: case 0x0161: case 0x015F: return "s";
    case 0x015A: case 0x0160: case 0x015E: return "S";
    case 0x017A: case 0x017C: case 0x017E: return "z";
    case 0x0179: case 0x017B: case 0x017D: return "Z";
    case 0x00DF: return "ss";
    case 0x00E6: return "ae";  case 0x00C6: return "AE";
    case 0x0153: return "oe";  case 0x0152: return "OE";
    case 0x00F8: return "o";   case 0x00D8: return "O";
    case 0x0142: return "l";   case 0x0141: return "L";
    case 0x00F0: return "d";   case 0x0111: return "d";
    case 0x00FE: return "th";  case 0x00DE: return "Th";
    default: return nullptr;
  }
}

// ---------------------------------------------------------------------------
// Per-OS Unicode escapes (fallback for codepoints with no transliteration)
// ---------------------------------------------------------------------------
// Windows decodes Alt+numpad before applying the keyboard layout, so the result
// is layout-independent — which is exactly what breaks under Citrix and other
// remote clients that re-map scancodes. NumLock must be on for the numpad to
// register as digits; the host tells us its state via the HID LED report, and we
// restore whatever it was.
static void altCode(uint8_t c) {
  const uint8_t gap = gDelay > 12 ? gDelay : 12;
  const bool toggledNum = !gNumLock;
  if (toggledNum) { emitKey(KC_NUMLOCK, 0, gap); delay(gap * 2); }

  char dec[5];
  snprintf(dec, sizeof(dec), "%u", (unsigned)c);
  // Alt must stay down across every digit; releasing between them types
  // nothing at all.
  rawReport(MOD_ALT, 0);
  delay(gap);
  for (char* d = dec; *d; d++) {
    const uint8_t k = (*d == '0') ? KC_KP0 : (uint8_t)(KC_KP1 + (*d - '1'));
    rawReport(MOD_ALT, k); delay(gap);
    rawReport(MOD_ALT, 0); delay(gap);
  }
  rawReport(0, 0);                 // releasing Alt commits the character
  delay(gap);

  if (toggledNum) { emitKey(KC_NUMLOCK, 0, gap); delay(gap * 2); }
}

// Letters and digits survive every Latin layout; punctuation is what moves.
static inline bool isAsciiPunct(uint32_t cp) {
  if (cp <= 0x20 || cp >= 0x7F) return false;
  if (cp >= '0' && cp <= '9') return false;
  if (cp >= 'A' && cp <= 'Z') return false;
  if (cp >= 'a' && cp <= 'z') return false;
  return true;
}

// Pastes whatever the user left on the clipboard. Only letter keys are
// involved, so this works even where the layout mapping breaks punctuation.
static void pasteFromClipboard() {
  const uint8_t hold = gDelay > 8 ? gDelay : 8;
  const uint8_t mod = (gOS == OS_MAC) ? 0x08 /* Cmd */ : 0x01 /* Ctrl */;
  emitKey(0x19 /* V */, mod, hold);
}

// Routes one ASCII character by the current strategy. False: nothing typed.
static bool emitAscii(uint8_t c) {
  if (gPasteChar != 0 && c == gPasteChar) { pasteFromClipboard(); return true; }
  if (gAltCodes && gOS == OS_WINDOWS && isAsciiPunct(c)) { altCode(c); return true; }
  return writeAscii(c);
}

static bool unicodeEscape(uint32_t cp) {
  if (gOS == OS_LINUX) {
    // ibus/GTK: Ctrl+Shift+U, hex digits, Enter.
    const uint8_t hold = gDelay > 8 ? gDelay : 8;
    emitKey(0x18 /* 'u' */, MOD_SHIFT | 0x01 /* Ctrl */, hold);
    delay(hold);
    char hex[9]; snprintf(hex, sizeof(hex), "%x", cp);
    for (char* h = hex; *h; h++) { writeAscii((uint8_t)*h); tick(); }
    emitKey(KC_ENTER, 0, hold);
    return true;
  }
  if (gOS == OS_WINDOWS) {
    if (cp > 0xFF) return false;      // Alt+decimal only reaches Latin-1
    altCode((uint8_t)cp);
    return true;
  }
  // macOS has no layout-independent escape. Option+hex only works when the user
  // has selected the "Unicode Hex Input" input source, which we cannot detect,
  // so we decline rather than emit garbage into their document.
  return false;
}

// ---------------------------------------------------------------------------
TypeResult typerWriteUtf8(const uint8_t* buf, size_t len) {
  TypeResult r{0, 0, 0, false};
  size_t i = 0;
  while (i < len) {
    // A pulled cable or a sleeping computer must end the message here, so the
    // phone hears "stopped after N" rather than a success it never got.
    if (!typerTargetReady()) { r.hostLost = true; break; }
    uint32_t cp;
    i += utf8Next(buf + i, len - i, &cp);

    if (cp == 0x15) {
      // Soft line break: Shift+Enter adds a line without submitting a chat
      // message or form, which a bare Enter would.
      emitKey(KC_ENTER, MOD_SHIFT, gDelay > 8 ? gDelay : 8);
      tick(); r.typed++; r.keystrokes++; continue;
    }

    if (cp == '\n' || cp == '\r') {
      // Collapse CRLF so a commit does not fire two Returns.
      if (cp == '\r' && i < len && buf[i] == '\n') i++;
      emitKey(KC_ENTER, 0, gDelay > 8 ? gDelay : 8);
      tick(); r.typed++; r.keystrokes++; continue;
    }
    // Cursor keys ride in the text stream as unused control bytes, so a login
    // sequence stays one ordinary message and needs no extra protocol. They move
    // the caret rather than adding text, so they are not counted for undo.
    if (cp >= 0x11 && cp <= 0x14) {
      const uint8_t hold = gDelay > 8 ? gDelay : 8;
      switch (cp) {
        case 0x11: emitKey(KC_DOWN, 0, hold);  break;
        case 0x12: emitKey(KC_UP, 0, hold);    break;
        case 0x13: emitKey(KC_LEFT, 0, hold);  break;
        case 0x14: emitKey(KC_RIGHT, 0, hold); break;
      }
      tick();
      r.typed++;
      continue;
    }
    if (cp == '\t') {
      emitKey(KC_TAB, 0, gDelay > 8 ? gDelay : 8);
      tick(); r.typed++; r.keystrokes++; continue;
    }
    if (cp >= 0x20 && cp < 0x7F) {
      if (emitAscii((uint8_t)cp)) { tick(); r.typed++; r.keystrokes++; }
      else r.dropped++;
      continue;
    }
    // Other control characters have no safe keystroke. Report them as dropped
    // so the phone hears about it and no final Enter follows.
    if (cp < 0x20 || cp == 0x7F) { r.dropped++; continue; }

    if (const char* sub = translit(cp)) {
      // One codepoint can expand to several characters ("--" for an em dash),
      // so count what was actually sent, not what was requested.
      // Transliterations contain shifted characters too — "(TM)", "!=" — so
      // they must go through the same staging.
      bool all = true;
      for (const char* s = sub; *s; s++) {
        if (emitAscii((uint8_t)*s)) { tick(); r.keystrokes++; } else all = false;
      }
      if (all) r.typed++; else r.dropped++;
      continue;
    }
    if (unicodeEscape(cp)) { r.typed++; r.keystrokes++; tick(); continue; }
    r.dropped++;
  }
  rawReport(0, 0);
  return r;
}

// '@' sits in a different place on every layout, and letters/digits type
// correctly here, so tagging each candidate with a letter makes the result
// readable no matter which one lands.
void typerProbeAtSign() {
  struct Candidate { char tag; uint8_t keycode; uint8_t mods; const char* layout; };
  static const Candidate kCandidates[] = {
    {'a', 0x1F, MOD_SHIFT, "US  Shift+2"},
    {'b', 0x34, MOD_SHIFT, "UK  Shift+apostrophe"},
    {'c', 0x14, MOD_ALTGR, "DE  AltGr+Q"},
    {'d', 0x1F, MOD_ALTGR, "ES  AltGr+2"},
    {'e', 0x27, MOD_ALTGR, "FR  AltGr+0"},
    {'f', 0x2F, MOD_ALTGR, "     AltGr+["},
    {'g', 0x33, MOD_ALTGR, "     AltGr+semicolon"},
  };
  const uint8_t hold = gDelay > 12 ? gDelay : 12;
  for (const Candidate& c : kCandidates) {
    writeAscii((uint8_t)c.tag);
    delay(hold);
    emitKey(c.keycode, c.mods, hold);
    delay(hold);
    writeAscii(' ');
    delay(hold);
  }
}

// Candidate positions for the characters the first probe left unresolved.
void typerProbeQuoteHash() {
  struct Candidate { char tag; uint8_t keycode; uint8_t mods; };
  static const Candidate kCandidates[] = {
    {'h', 0x1F, MOD_SHIFT},            // Shift+2
    {'i', 0x34, 0},                    // apostrophe unshifted
    {'j', 0x20, MOD_SHIFT},            // Shift+3
    {'k', 0x31, 0},                    // US backslash key
    {'l', 0x31, MOD_SHIFT},
    {'m', 0x32, 0},                    // key beside Enter
    {'n', 0x20, MOD_ALTGR},            // Option+3, the macOS British '#'
    {'o', 0x1F, MOD_ALTGR},            // Option+2
  };
  const uint8_t hold = gDelay > 12 ? gDelay : 12;
  for (const Candidate& c : kCandidates) {
    writeAscii((uint8_t)c.tag);
    delay(hold);
    emitKey(c.keycode, c.mods, hold);
    delay(hold);
    writeAscii(' ');
    delay(hold);
  }
}

void typerPressEnter() { emitKey(KC_ENTER, 0, gDelay > 8 ? gDelay : 8); }

uint16_t typerBackspace(uint16_t count) {
  const uint8_t hold = gDelay > 8 ? gDelay : 8;
  uint16_t i = 0;
  for (; i < count; i++) {
    if (!typerTargetReady()) break;
    emitKey(KC_BACKSPACE, 0, hold); tick();
  }
  return i;
}
