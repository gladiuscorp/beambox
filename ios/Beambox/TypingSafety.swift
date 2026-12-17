import Foundation

/// Rules that keep typed text from doing something the user did not ask for:
/// submitting a form, pasting the clipboard, or losing characters silently.
/// Same rules as Android's TypingSafety.kt; keep them in step.
enum TypingSafety {
    /// The text as the bridge should receive it.
    ///
    /// Line breaks of every kind (LF, CR, CRLF, VT, FF, NEL, U+2028/2029) are
    /// treated alike. CRLF is one Character in Swift, so it is one break here.
    /// - `strict` (Clinical Safety Mode): a space. Shift+Enter submits some
    ///   forms and moves focus in others, so no break key is ever pressed.
    /// - `softBreaks`: Shift+Enter (firmware 4+), which adds a line without
    ///   submitting a chat box; older firmware gets a space, never a bare Enter.
    /// - otherwise: a plain Enter.
    /// Tab becomes a space in strict mode, so focus never jumps to another
    /// field. Other control characters (raw cursor or soft-break bytes) never
    /// come from dictation and could steer the cursor, so they become spaces.
    static func bridgeText(_ text: String, softBreaks: Bool, firmwareVersion: Int?, strict: Bool = false) -> String {
        let lineBreak: String
        if strict { lineBreak = " " }
        else if softBreaks {
            lineBreak = (firmwareVersion ?? 0) >= Proto.softBreakMinFirmware ? String(Proto.softBreak) : " "
        } else { lineBreak = "\n" }
        var out = String.UnicodeScalarView()
        let scalars = Array(text.unicodeScalars)
        var i = 0
        while i < scalars.count {
            let v = scalars[i].value
            i += 1
            switch v {
            case 0x0D:
                if i < scalars.count, scalars[i].value == 0x0A { i += 1 }
                out.append(contentsOf: lineBreak.unicodeScalars)
            case 0x0A, 0x0B, 0x0C, 0x85, 0x2028, 0x2029:
                out.append(contentsOf: lineBreak.unicodeScalars)
            case 0x09:
                out.append(strict ? " " : "\t")
            case 0x00..<0x20, 0x7F:
                out.append(" ")
            default:
                out.append(scalars[i - 1])
            }
        }
        return String(out)
    }

    /// Characters the bridge would drop on this computer. Mirrors firmware typer.cpp.
    static func untypable(_ text: String, os: HostOS, layout: HostLayout) -> [String] {
        var seen = Set<String>()
        var out: [String] = []
        for scalar in text.unicodeScalars {
            let cp = Int(scalar.value)
            let bad: Bool
            switch cp {
            // bridgeText turns every control character into a key or a space.
            case ..<0x20, 0x7F, 0x85, 0x2028, 0x2029: bad = false
            case 0x20...0x7E: bad = layout == .uk && (cp == 0x5C || cp == 0x7C)
            default:
                if transliterated.contains(cp) { bad = false }
                else if os == .linux { bad = false }
                else if os == .windows { bad = cp > 0xFF }
                else { bad = true }
            }
            let s = String(scalar)
            if bad, seen.insert(s).inserted { out.append(s) }
        }
        return out
    }

    /// Splits text into pieces of at most `maxBytes` UTF-8 bytes, breaking after
    /// whitespace where possible, so long dictation goes as several commits.
    /// Returns nil if some single character is larger than `maxBytes` (an
    /// absurd grapheme cluster), so the caller refuses before typing anything.
    static func split(_ text: String, maxBytes: Int) -> [String]? {
        if text.utf8.count <= maxBytes { return [text] }
        var pieces: [String] = []
        var current = ""
        var currentBytes = 0
        var lastBreak: String.Index?
        for ch in text {
            let n = String(ch).utf8.count
            if n > maxBytes { return nil }
            if currentBytes + n > maxBytes, !current.isEmpty {
                if let b = lastBreak {
                    pieces.append(String(current[..<b]))
                    current = String(current[b...])
                    // The carried tail plus this character can still be too
                    // big; then the tail goes on its own.
                    if current.utf8.count + n > maxBytes {
                        pieces.append(current)
                        current = ""
                    }
                } else {
                    pieces.append(current)
                    current = ""
                }
                currentBytes = current.utf8.count
                lastBreak = nil  // the tail starts after the last whitespace, so it has none
            }
            current.append(ch)
            currentBytes += n
            if ch.isWhitespace { lastBreak = current.endIndex }
        }
        if !current.isEmpty { pieces.append(current) }
        // Belt and braces: every piece must fit before the first one is sent.
        guard pieces.allSatisfy({ !$0.isEmpty && $0.utf8.count <= maxBytes }),
              pieces.joined() == text else { return nil }
        return pieces
    }

    private static let transliterated: Set<Int> = [
        0x00A0, 0x00A3, 0x00A5, 0x00A9, 0x00AE, 0x00B7, 0x00BC, 0x00BD,
        0x00BE, 0x00C0, 0x00C1, 0x00C2, 0x00C3, 0x00C4, 0x00C5, 0x00C6,
        0x00C7, 0x00C8, 0x00C9, 0x00CA, 0x00CB, 0x00CC, 0x00CD, 0x00CE,
        0x00CF, 0x00D1, 0x00D2, 0x00D3, 0x00D4, 0x00D5, 0x00D6, 0x00D7,
        0x00D8, 0x00D9, 0x00DA, 0x00DB, 0x00DC, 0x00DE, 0x00DF, 0x00E0,
        0x00E1, 0x00E2, 0x00E3, 0x00E4, 0x00E5, 0x00E6, 0x00E7, 0x00E8,
        0x00E9, 0x00EA, 0x00EB, 0x00EC, 0x00ED, 0x00EE, 0x00EF, 0x00F0,
        0x00F1, 0x00F2, 0x00F3, 0x00F4, 0x00F5, 0x00F6, 0x00F7, 0x00F8,
        0x00F9, 0x00FA, 0x00FB, 0x00FC, 0x00FD, 0x00FE, 0x00FF, 0x0100,
        0x0101, 0x0102, 0x0103, 0x0104, 0x0105, 0x0106, 0x0107, 0x0108,
        0x0109, 0x010C, 0x010D, 0x0111, 0x0112, 0x0113, 0x0116, 0x0117,
        0x0118, 0x0119, 0x011A, 0x011B, 0x012A, 0x012B, 0x0141, 0x0142,
        0x0143, 0x0144, 0x0147, 0x0148, 0x014C, 0x014D, 0x0150, 0x0151,
        0x0152, 0x0153, 0x015A, 0x015B, 0x015E, 0x015F, 0x0160, 0x0161,
        0x016A, 0x016B, 0x016E, 0x016F, 0x0179, 0x017A, 0x017B, 0x017C,
        0x017D, 0x017E, 0x2007, 0x2009, 0x2013, 0x2014, 0x2015, 0x2018,
        0x2019, 0x201B, 0x201C, 0x201D, 0x201F, 0x2022, 0x2026, 0x202F,
        0x2032, 0x2033, 0x20AC, 0x2122, 0x2190, 0x2192, 0x2260, 0x2264,
        0x2265,
    ]
}

/// Small private files for text the user dictated or taught the app: complete
/// file protection (unreadable while the phone is locked) and excluded from
/// iCloud and computer backups, unlike UserDefaults.
enum ProtectedStore {
    private static var directory: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        var dir = base.appendingPathComponent("Private", isDirectory: true)
        if !FileManager.default.fileExists(atPath: dir.path) {
            try? FileManager.default.createDirectory(
                at: dir, withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.complete])
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? dir.setResourceValues(values)
        }
        return dir
    }

    static func read(_ name: String) -> String? {
        guard let data = try? Data(contentsOf: directory.appendingPathComponent(name)) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// Returns false if the value could not be saved (or removed).
    @discardableResult
    static func write(_ name: String, _ value: String) -> Bool {
        var url = directory.appendingPathComponent(name)
        if value.isEmpty {
            do { try FileManager.default.removeItem(at: url) } catch {
                return !FileManager.default.fileExists(atPath: url.path)
            }
            return true
        }
        // If the phone is locked mid-write the write fails; the text stays in
        // memory and is saved on the next change.
        do {
            try Data(value.utf8).write(to: url, options: [.atomic, .completeFileProtection])
        } catch {
            return false
        }
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        return true
    }

    /// Moves a value out of UserDefaults (unencrypted, backed up) on first run.
    /// The old copy is deleted only once the protected copy reads back intact.
    /// Returns the value still sitting in UserDefaults if the move failed, so
    /// the caller can keep using it this session and retry next launch.
    static func migrate(defaultsKey: String, to name: String) -> String? {
        let defaults = UserDefaults.standard
        guard let old = defaults.string(forKey: defaultsKey) else { return nil }
        if old.isEmpty {
            defaults.removeObject(forKey: defaultsKey)
            return nil
        }
        if let existing = read(name), !existing.isEmpty {
            // A protected copy already exists: written after an earlier failed
            // move, from this very value plus later edits, so it is the newer one.
            defaults.removeObject(forKey: defaultsKey)
            return nil
        }
        guard write(name, old), read(name) == old else { return old }
        defaults.removeObject(forKey: defaultsKey)
        return nil
    }
}
