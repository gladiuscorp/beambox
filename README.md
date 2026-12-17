# Beambox

Dictate on your phone and have it typed into any computer. Speech recognition runs
entirely on the phone; the finished text goes over Bluetooth to a small ESP32-S3 board
plugged into the computer, which types it as if it were a USB keyboard. No cloud, no
account, nothing to install on the computer.

```
 ┌───────────────┐  Bluetooth (paired)  ┌──────────────┐   USB keyboard   ┌──────────┐
 │ Android / iOS │ ───────────────────▶ │   ESP32-S3   │ ───────────────▶ │  PC/Mac  │
 │  local speech │      text only       │    bridge    │    keystrokes    │          │
 └───────────────┘                      └──────────────┘                  └──────────┘
```

> **Not a medical device.** Beambox is a general dictation tool. It can mishear words,
> including drug names and doses. Read everything before you rely on it.

## Build your own

### 1. Get a board

Any **ESP32-S3** dev board works. It must be the **S3**: it is the ESP32 with a native
USB port that can act as a keyboard. Classic ESP32, C3 and C6 boards cannot.

Easiest is a board with **two USB-C ports**, usually labelled `COM`/`UART` and `USB`
(for example the ESP32-S3-DevKitC-1 or one of its many clones):

- `COM` / `UART`: for installing the firmware.
- `USB`: plugs into the computer you want to type on.

Single-port boards work too, but you must wire the native USB pins (GPIO19/20) yourself.

### 2. Install the firmware

**From your browser (no tools needed):** open the
[web installer](https://gladiuscorp.github.io/beambox/) in Chrome or Edge on a
computer, plug the board in by its `COM` port, and click **Install**.

**Or from source** with `arduino-cli`, the `esp32` core and `NimBLE-Arduino`:

```bash
arduino-cli core install esp32:esp32 && arduino-cli lib install NimBLE-Arduino
python3 tools/firmware_signing.py keygen   # once: your own update-signing key
./tools/build_firmware.sh                  # compile, sign, copy to the iOS app
./tools/flash.sh
```

Updates over Bluetooth must be signed. The bridge refuses an image that is not signed
by the key in `firmware/Beambox/ota_pubkey.h`, or that is older than what it runs.
`keygen` writes your private key to `~/.beambox/firmware-signing-key.pem` and your
public key into `ota_pubkey.h`, so bridges you flash accept updates you build. Back the
private key up offline. Flashing over a USB cable never needs a signature.

`flash.sh` sets **USB Mode to `USB-OTG (TinyUSB)`**. With the default
`Hardware CDC and JTAG` the board shows up as a serial port instead of a keyboard and
never types anything.

Then move the cable to the board's `USB` port and plug it into the computer you want to
type on. The computer sees a new keyboard; nothing needs installing there.

### 3. Get your passkey

The first time the board starts, it makes up its own random six-digit passkey and keeps
it. There is no shared default, so nobody nearby can pair with your board.

To see it, open the web installer's **Logs & Console** (or any serial monitor on the
`COM` port at 115200 baud) and **press the board's `BOOT` button**. For the next two
minutes it prints:

```
Beambox BLE pairing passkey: 123456
```

The board never types the passkey into the computer: anyone at that computer could
read it.

| Button | What happens |
|---|---|
| Press `BOOT` | Lets a new phone pair for the next 2 minutes, and prints the passkey on the `COM` port |
| Hold `BOOT` for 10 s | Forgets every paired phone and computer, makes a **new** passkey, and restarts (the light blinks white). Do this before giving the board away. |

### 4. Install the app and pair

**Android** (Android 10+, 64-bit). Build it yourself (below), or install the APK from
[Releases](https://github.com/gladiuscorp/beambox/releases).

**iOS** (iOS 17+). Build it with Xcode (below).

In the app, tap the connection chip at the top, choose **Beambox**, and enter the
passkey. After that the phone reconnects by itself. The chip reads **Ready** when the
board is paired and plugged into a computer.

Download a speech model in Settings (Small English, about 190 MB, is a good start), tap
**Dictate**, speak, tap **Stop**, then **Send**. The board types wherever your cursor is.

## Build the apps

### Android

Needs JDK 17+, the Android SDK with NDK 27 and CMake 3.22, and `local.properties`
pointing at your SDK (Android Studio sets this up).

```bash
./tools/fetch_whisper.sh
cd android && ./gradlew :app:installDebug
```

The app id is `com.beambox.oss`. Only `arm64-v8a` is built; local speech recognition on
32-bit phones is too slow to be useful. If `firmware/build/Beambox.ino.bin` exists (build the
firmware first), the APK carries it, and the app can update a paired board over
Bluetooth from Settings → Bridge firmware.

Models download from Hugging Face by default. To serve them from your own HTTPS server,
set `beamboxModelBaseUrl=https://…` in `android/gradle.properties`. Model files already
on the phone, for example in Downloads, can be added with **Settings → Import model
files**; the app recognises them by checksum, whatever they are called.

### iOS

```bash
./tools/fetch_whisper.sh
./tools/build_whisper_ios.sh     # builds ios/Vendor/whisper.xcframework
open ios/Beambox.xcodeproj
```

Choose your own team under Signing & Capabilities, and change the bundle identifier if
Xcode asks. The iOS app runs Whisper models; MedASR is Android only for now.

## Layout

| Path | What |
|---|---|
| `firmware/Beambox/` | ESP32-S3 sketch: Bluetooth → USB keyboard |
| `firmware/Beambox/protocol.h` | The Bluetooth contract. Mirrored in `android/…/ble/BeamboxLink.kt` and `ios/Beambox/BridgeLink.swift`; change them together |
| `android/` | Android app (Kotlin, Compose, whisper.cpp via JNI, ONNX Runtime for MedASR) |
| `ios/` | iOS app (SwiftUI, whisper.cpp) |
| `docs/` | The browser-based firmware installer (GitHub Pages) |
| `tools/` | Flashing, whisper.cpp build, and MedASR export scripts |

### Build with Google MedASR

MedASR is gated upstream. Accept its terms and download the checkpoint locally, then export it:

```bash
hf auth login
hf download google/medasr --local-dir models/google-medasr --exclude 'lm_6.kenlm'
python tools/export_medasr.py models/google-medasr
python tools/build_medasr_lexicon.py
python tools/build_medasr_lm.py
```

The export needs `onnx`, `onnxruntime`, `torch` and `transformers`; the lexicon build needs
only the standard library; the language model build needs `numpy`, and about 4 GB of memory
for a few minutes. `lm_6.arpa.xz` is 240 MB and is read by those last two steps only. Every
step writes into `models/google-medasr/`, which source control ignores along with the
checkpoint and your credentials.

MedASR is never bundled into the app, because Google's terms do not allow passing it
on. Copy `medasr-int8-topk.onnx`, `medasr-lexicon.bin`, `medasr-lm.bin` and
`tokenizer.json` to the phone and add all four with **Settings → Import model files**.
The app checks each file against the size and SHA-256 pinned in `android/…/asr/ModelStore.kt`
and refuses anything that differs. A different toolchain can produce different bytes;
if yours does, update those pins and rebuild. Then choose **Google MedASR** under
Final transcript model.

### Why MedASR spells words that do not exist

MedASR is a CTC model with a 512-piece vocabulary, so it spells "belly" as `▁b` + `el` +
`ly`, choosing each piece from about 40 ms of audio on its own. One weak frame is enough to
produce a word nobody has written — "beely" for "belly", "cturated" for "saturated". Whisper
does this far less because it predicts each of its 50,000 pieces from the text so far.

Google's own answer is beam search against a 6-gram language model over those same pieces,
worth roughly a quarter of the word error rate (9.3% → 6.9% on their general medicine set),
but that model is 704 MB. `tools/build_medasr_lm.py` prunes it to about a million of its
33.5 million n-grams with Stolcke's relative-entropy criterion, weighting n-grams inside a
single word 100× so that spelling is the last thing to go, and quantizes the rest to 5.8 MB.
The graph ends in `LogSoftmax` + `TopK` instead of `ArgMax`, handing Java the eight best
pieces per frame, and `MedAsrBeamSearch` runs a CTC prefix beam search over them that scores
every candidate transcript by the audio, the language model, and a small preference for words
the lexicon knows. The runner-up piece now wins when the audio only barely preferred a
misspelling, and word boundaries can move, so "fineneedle" comes out as "fine-needle".

The language model spells drug names and anatomy the lexicon lacks — metoprolol, gabapentin
and echocardiogram are all missing from it — and a word that neither knows is still written
when the audio clearly says it, so a new drug name survives instead of turning into a
plausible wrong word.

MedASR also has no level normalization of its own, and the phone records with automatic gain
off, so a quiet recording reached the model far below the loudness it was trained on.
`MedAsrLevel` now scales each pass so its loudest tenth sits at one fixed level.

Measured on 1,092 synthetic dictations (91 medical sentences read by 12 macOS voices in six
accents), decoded from the same int8 model the phone runs:

| Audio | Word error rate, before → after | Non-words left, before → after |
|---|---|---|
| Clean | 6.9% → 6.1% | 29 → 13 |
| Pink noise at 10 dB SNR | 21.3% → 16.4% | 33 → 7 |
| The same, recorded quietly | 25.4% → 16.4% | 27 → 7 |

Non-words were counted by hand, leaving out real words the lexicon lacks. Synthetic voices are
no substitute for real dictation, so re-measure after tuning. `LANGUAGE_MODEL_WEIGHT` and
`UNKNOWN_WORD_PENALTY` in `MedAsrBeamSearch.kt` are the dials: raising either removes more
non-words at the risk of more plausible wrong words.

Two things decoding cannot fix. Most of what remains is long drug names the voices
mispronounced ("ondansetronia"), where the right pieces were never among the model's
alternatives. And MedASR was trained on de-identified notes, so in noise it occasionally
writes a placeholder such as `[Age]-year-old` where an age was spoken; it is left in for you
to correct rather than replaced with a guess.

`tools/build_medasr_lexicon.py` builds the lexicon from the same n-gram file. It is a
6-gram over MedASR's own pieces, where `#` marks a word start, so any n-gram holding a word
start, some continuations and the next word start spells one complete word. That harvests
about 48,000 words the corpus actually uses, though never a long one: with 512 pieces
"hypertension" is seven pieces and can never fit inside a 6-gram. A plain word list
(`/usr/share/dict/words` by default, `--extra-words` to override) fills that in, ranked
below the corpus words. The result is 269,000 words in 3.8 MB.

A build without `medasr-lm.bin` falls back to `MedAsrWordRepair`, which re-searches the
alternatives one word at a time for a spelling the lexicon recognises. A replacement only
happens when the audio supports the real word nearly as well as what was dictated, so a drug
name or surname the lexicon has never seen survives untouched — a plausible wrong word would
be far worse than a visibly broken one. Every decision, taken or refused, prints to
`adb logcat -s beambox-medasr` with the score gap it was judged on; `MAX_ACOUSTIC_GAP` in
`MedAsrWordRepair.kt` is the dial.

With **Convert spoken punctuation** enabled, “period,” “comma,” “question mark,” “colon,”
“new line,” and “new paragraph” become symbols. Say “literal period” to keep the word.
“Next paragraph” presses Enter once, including when spoken by itself. “New paragraph”
and “paragraph break” insert a blank line (two Enter presses).
MedASR's known malformed markers `{next} para}graph}` and `{next para}graph}`
also become one Enter. With Clinical Safety Mode on, every line break and tab is typed as a
space instead, because Enter, Shift+Enter and Tab can submit a form or move to another field.

The chip next to the settings icon reads **Ready** only when the ESP32 is both connected to
the phone *and* enumerated by a host. **No USB** means it is powered but not plugged into a
computer — typically a charger by mistake.

### Why two models

whisper's encoder always processes a padded 30-second window, so a one-second
utterance costs exactly as much as a fifteen-second one. Measured on a Snapdragon 8
Elite, one pass over `small` is ~2.2 s no matter how little you said — far too slow to
show text as you speak.

So the preview and the final transcript use different models on separate contexts:
`base`/`tiny` normally drives the live text, and your chosen final model produces the
authoritative transcript when you stop. English-only weights improve English recognition;
multilingual weights remain selectable for every other language. The optional Accurate
preview mode uses a longer 18-second acoustic window and a three-path beam search. The final
pass also shrinks its encoder context to fit the actual audio, which roughly halves the wait
after you stop speaking.

If any of this is edited, re-measure rather than assume — `adb logcat -s beambox-perf`
prints the timing of every pass.

### Settings worth knowing

- **Stop on silence** — off by default: tap Stop when finished (recordings are limited
  to five minutes). Upgrading resets the former five-second default to off. Other
  chosen durations are retained. Quiet speech can still fool the optional energy
  detector; leave this off if you want to control when dictation ends.

- **Beam size** — the accuracy/latency dial. Defaults to 1 (off); raising it multiplies
  decode cost for modest gains on clean dictation.
- **Preview quality** — Fast uses greedy decoding; Accurate uses more acoustic context and
  beam search. Use Fast if the selected preview model cannot keep up with your phone.
- **English-only models** — generally improve English recognition, especially at Base size.
  Changing the spoken language automatically switches an incompatible `.en` model back to
  its multilingual counterpart.
- **Vocabulary hint** — names and jargon you dictate often, fed to Whisper as context.
  This is the single highest-leverage setting for proper nouns.
- **Computer operating system** — selects the non-ASCII fallback strategy. See below.
- **Keystroke delay** — raise it if characters go missing; some hosts drop fast HID input.

## Known limits

**Keyboard layout.** HID transmits key positions, not characters. The firmware assumes the
host is on a **US layout**. On any other layout, punctuation will come out wrong — `Y`/`Z`
swap on German, symbols move on French, and so on. Fixing this properly means a per-layout
keycode table in `typer.cpp`.

**Non-ASCII.** Whisper emits curly quotes, em dashes and ellipses constantly, so `typer.cpp`
transliterates those (and accented Latin letters) to their ASCII equivalents. Anything with
no ASCII equivalent falls back to a per-OS Unicode escape, which works on Linux (ibus),
partly on Windows, and **not at all on macOS** — macOS has no layout-independent escape, so
those characters are dropped rather than mangled. Dictating English is unaffected; dictating
Japanese will not work.

**Security.** Anything that can write to the BLE characteristics can type arbitrary keystrokes
into your computer. The firmware therefore requires a bonded, authenticated, MITM-protected
link, and the app bonds explicitly before writing. Pairing uses a random per-device passkey
stored in NVS, which only someone holding the board can read over its UART port. A
seller can seal a board (`BEAMBOX-SEAL` on UART) so it never prints the passkey again. The
board replies `BEAMBOX-SEAL-OK` only after the sealed flag and the passkey both read back from
flash (otherwise `BEAMBOX-SEAL-FAILED <reason>`); a provisioning tool should then send
`BEAMBOX-REBOOT` and confirm the boot banner says it is sealed before recording the board.
If its storage cannot be read, a board behaves as sealed and keeps the passkey to itself.
Bluetooth firmware updates must carry an ECDSA P-256 signature (see `tools/firmware_signing.py`). Do not relax `setSecurityAuth`.

**Model download.** Weights come from a pinned whisper.cpp revision on HuggingFace over
HTTPS. Downloads enforce secure redirects, available-storage checks, exact lengths, the GGML
file header, and a pinned SHA-256 digest before native code is allowed to parse a model.

## Protocol reliability

`COMMIT` and `UNDO` carry a transaction ID. Android keeps the transcript until firmware
reports a matching terminal status, so a BLE write acknowledgement alone can never be
mistaken for successful typing. Messages over the firmware's 8192-byte staging limit are
rejected on the phone before transfer. The Android app and firmware must therefore be
updated together; an older six-byte status-frame firmware is reported as incompatible.

## License

Code: [GNU GPL v3](LICENSE). You may use, change and share it, including commercially;
if you distribute a changed version, you must publish its source under the same license.

Third-party parts keep their own licenses: whisper.cpp (MIT), NimBLE-Arduino (Apache-2.0),
the ESP32 Arduino core (LGPL-2.1), ONNX Runtime (MIT), and the bundled Silero VAD model (MIT). Speech models are not included and
are covered by their own terms: Whisper (MIT) and Google MedASR (Health AI Developer
Foundations terms).

"Beambox" and its logo are not covered by the code license. Forks are welcome; please
give yours a different name.
