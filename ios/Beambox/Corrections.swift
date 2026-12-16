import Foundation

/// A word the recognizer keeps getting wrong, and what was meant. With `before` or
/// `after` set it only applies next to that word, so "back" can become "VAC" in
/// "back dressing" while "lower back pain" is left alone.
struct Correction: Equatable, Hashable, Identifiable {
    let heard: String
    let meant: String
    var before: String = ""
    var after: String = ""

    var id: String { "\(before)\t\(heard)\t\(after)" }
    var hasContext: Bool { !before.isEmpty || !after.isEmpty }

    /// How the fix reads in a sentence: "back dressing → VAC dressing".
    var label: String { "\(inContext(heard)) → \(inContext(meant))" }

    private func inContext(_ middle: String) -> String {
        [before, middle, after].filter { !$0.isEmpty }.joined(separator: " ")
    }
}

/// Learns fixes from the user's own edits to the transcript, and applies them to
/// later transcriptions. Direct port of Android's Corrections.kt.
enum Corrections {
    private static let maxWords = 3
    private static let maxChangedTokens = 400

    private static let whitespace = try! NSRegularExpression(pattern: "\\s+")
    private static let edges = try! NSRegularExpression(pattern: "^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$")

    private static let meaningWords: Set<String> = [
        "left", "right", "bilateral", "upper", "lower", "anterior", "posterior", "medial",
        "lateral", "proximal", "distal", "no", "not", "yes", "denies", "without", "with",
        "positive", "negative", "normal", "abnormal", "increase", "increased", "decrease",
        "decreased", "high", "low", "before", "after", "above", "below", "mild", "moderate",
        "severe", "acute", "chronic", "he", "she", "him", "her", "his", "hers",
    ]

    private static let weakNeighbours: Set<String> = [
        "a", "an", "the", "and", "or", "of", "to", "in", "on", "at", "for", "with", "is",
        "was", "are", "be", "his", "her", "their", "my", "your", "this", "that", "it",
    ]

    static func create(heard: String, meant: String, before: String = "", after: String = "") -> Correction? {
        let h = words(heard).joined(separator: " ").lowercased()
        let m = words(meant).joined(separator: " ")
        guard !h.isEmpty, !m.isEmpty, h != m else { return nil }
        return Correction(
            heard: h,
            meant: m,
            before: words(before).joined(separator: " ").lowercased(),
            after: words(after).joined(separator: " ").lowercased()
        )
    }

    static func add(_ rules: [Correction], _ rule: Correction) -> [Correction] {
        rules.filter { !($0.heard == rule.heard && $0.before == rule.before && $0.after == rule.after) } + [rule]
    }

    static func apply(_ text: String, rules: [Correction]) -> String {
        guard !rules.isEmpty, !text.isEmpty else { return text }
        var out = text
        let sorted = rules.sorted { $0.hasContext && !$1.hasContext }
        for rule in sorted {
            guard let re = pattern(rule) else { continue }
            var result = ""
            var last = out.startIndex
            for match in re.matches(in: out, range: NSRange(out.startIndex..., in: out)) {
                guard let full = Range(match.range, in: out),
                      let g1 = Range(match.range(at: 1), in: out),
                      let g2 = Range(match.range(at: 2), in: out),
                      let g3 = Range(match.range(at: 3), in: out) else { continue }
                result += out[last..<full.lowerBound]
                result += out[g1]
                result += matchCase(found: String(out[g2]), meant: rule.meant)
                result += out[g3]
                last = full.upperBound
            }
            out = result + out[last...]
        }
        return out
    }

    static func learn(heard: String, sent: String) -> [Correction] {
        let old = tokens(heard)
        let new = tokens(sent)
        var prefix = 0
        while prefix < old.count && prefix < new.count && old[prefix].key == new[prefix].key {
            prefix += 1
        }
        var suffix = 0
        while suffix < old.count - prefix && suffix < new.count - prefix &&
                old[old.count - 1 - suffix].key == new[new.count - 1 - suffix].key {
            suffix += 1
        }
        let a = Array(old[prefix..<(old.count - suffix)])
        let b = Array(new[prefix..<(new.count - suffix)])
        if a.isEmpty || b.isEmpty || a.count > maxChangedTokens || b.count > maxChangedTokens {
            return []
        }

        var seen = Set<Correction>()
        var results: [Correction] = []
        for h in hunks(a, b) {
            if let c = suggest(
                old: old,
                from: prefix + h.oldFrom,
                to: prefix + h.oldTo,
                replacement: Array(new[(prefix + h.newFrom)..<(prefix + h.newTo)])
            ), seen.insert(c).inserted {
                results.append(c)
            }
        }
        return results
    }

    static func encode(_ rules: [Correction]) -> String {
        rules.map { [$0.heard, $0.meant, $0.before, $0.after].joined(separator: "\t") }
            .joined(separator: "\n")
    }

    static func decode(_ stored: String) -> [Correction] {
        stored.split(whereSeparator: \.isNewline).compactMap { line in
            let f = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            guard f.count >= 2 else { return nil }
            return create(
                heard: f[0],
                meant: f[1],
                before: f.count > 2 ? f[2] : "",
                after: f.count > 3 ? f[3] : ""
            )
        }
    }

    // MARK: - Matching

    private static func pattern(_ rule: Correction) -> NSRegularExpression? {
        func phrase(_ s: String) -> String {
            s.split(separator: " ")
                .map { NSRegularExpression.escapedPattern(for: String($0)) }
                .joined(separator: "[ \\t]+")
        }
        let before = rule.before.isEmpty ? "" : phrase(rule.before) + "[ \\t]+"
        let after = rule.after.isEmpty ? "" : "[ \\t]+" + phrase(rule.after)
        let pat = "(?i)(?<![\\p{L}\\p{N}-])(\(before))(\(phrase(rule.heard)))(\(after))(?![\\p{L}\\p{N}-])"
        return try? NSRegularExpression(pattern: pat)
    }

    private static func matchCase(found: String, meant: String) -> String {
        guard let f = found.first, let m = meant.first, f.isUppercase, m.isLowercase else {
            return meant
        }
        return String(m).uppercased() + meant.dropFirst()
    }

    // MARK: - Learning

    private struct Token {
        let raw: String
        let word: String
        let key: String

        init(_ raw: String) {
            self.raw = raw
            let range = NSRange(raw.startIndex..., in: raw)
            let stripped = Corrections.edges.stringByReplacingMatches(in: raw, range: range, withTemplate: "")
            self.word = stripped
            self.key = stripped.isEmpty ? raw : stripped.lowercased()
        }
    }

    private struct Hunk {
        let oldFrom: Int, oldTo: Int, newFrom: Int, newTo: Int
    }

    private static func splitWhitespace(_ text: String) -> [String] {
        let range = NSRange(text.startIndex..., in: text)
        var parts: [String] = []
        var last = text.startIndex
        for m in whitespace.matches(in: text, range: range) {
            guard let r = Range(m.range, in: text) else { continue }
            let chunk = String(text[last..<r.lowerBound])
            if !chunk.isEmpty { parts.append(chunk) }
            last = r.upperBound
        }
        let tail = String(text[last...])
        if !tail.isEmpty { parts.append(tail) }
        return parts
    }

    private static func tokens(_ text: String) -> [Token] {
        splitWhitespace(text).map(Token.init)
    }

    private static func words(_ text: String) -> [String] {
        splitWhitespace(text).compactMap { raw in
            let range = NSRange(raw.startIndex..., in: raw)
            let w = edges.stringByReplacingMatches(in: raw, range: range, withTemplate: "")
            return w.isEmpty ? nil : w
        }
    }

    private static func hunks(_ a: [Token], _ b: [Token]) -> [Hunk] {
        var common = Array(repeating: Array(repeating: 0, count: b.count + 1), count: a.count + 1)
        for i in stride(from: a.count - 1, through: 0, by: -1) {
            for j in stride(from: b.count - 1, through: 0, by: -1) {
                if a[i].key == b[j].key {
                    common[i][j] = common[i + 1][j + 1] + 1
                } else {
                    common[i][j] = max(common[i + 1][j], common[i][j + 1])
                }
            }
        }
        var out: [Hunk] = []
        var i = 0, j = 0
        while i < a.count || j < b.count {
            if i < a.count && j < b.count && a[i].key == b[j].key {
                i += 1; j += 1; continue
            }
            let i0 = i, j0 = j
            while (i < a.count || j < b.count) && !(i < a.count && j < b.count && a[i].key == b[j].key) {
                if j >= b.count || (i < a.count && common[i + 1][j] >= common[i][j + 1]) {
                    i += 1
                } else {
                    j += 1
                }
            }
            out.append(Hunk(oldFrom: i0, oldTo: i, newFrom: j0, newTo: j))
        }
        return out
    }

    private static func suggest(old: [Token], from: Int, to: Int, replacement: [Token]) -> Correction? {
        let replaced = Array(old[from..<to])
        let heard = replaced.map(\.word).filter { !$0.isEmpty }
        let meant = replacement.map(\.word).filter { !$0.isEmpty }
        guard !heard.isEmpty, !meant.isEmpty, heard.count <= maxWords, meant.count <= maxWords else { return nil }
        if heard.contains(where: { $0.contains(where: \.isNumber) }) { return nil }
        if (heard + meant).contains(where: { meaningWords.contains($0.lowercased()) }) { return nil }
        guard var bare = create(heard: heard.joined(separator: " "), meant: meant.joined(separator: " ")) else {
            return nil
        }
        if heard.count > 1 { return bare }

        let right: String? = (to < old.count &&
            (replaced.last?.raw.last.map { $0.isLetter || $0.isNumber } ?? false) &&
            (old[to].raw.first.map { $0.isLetter || $0.isNumber } ?? false))
            ? old[to].word.lowercased() : nil
        let left: String? = (from > 0 &&
            (old[from - 1].raw.last.map { $0.isLetter || $0.isNumber } ?? false) &&
            (replaced.first?.raw.first.map { $0.isLetter || $0.isNumber } ?? false))
            ? old[from - 1].word.lowercased() : nil

        let useRight = right != nil && (!weakNeighbours.contains(right!) || left == nil || weakNeighbours.contains(left!))
        if useRight, let r = right {
            bare.after = r
            return bare
        } else if let l = left {
            bare.before = l
            return bare
        }
        return bare
    }
}
