import Foundation

/// Converts spoken punctuation commands ("comma", "new line") into symbols.
/// A direct port of the Android SpokenPunctuation.kt; keep the two in step.
enum SpokenPunctuation {
    /// `absorbsBefore`/`absorbsAfter` say how much of Whisper's *own* guessed
    /// punctuation a command swallows, so "daily period." does not type "..".
    private struct Command {
        let phrases: [String]
        let output: String
        var absorbsBefore = true
        var absorbsAfter = true
    }

    private static let commands: [Command] = [
        Command(phrases: ["new paragraph", "paragraph break"], output: "\n\n", absorbsBefore: false),
        Command(phrases: ["next paragraph", "new line", "next line", "newline", "line break"], output: "\n", absorbsBefore: false),
        Command(phrases: ["question mark"], output: "?"),
        Command(phrases: ["exclamation mark", "exclamation point"], output: "!"),
        Command(phrases: ["open parenthesis", "open parentheses"], output: "(", absorbsBefore: false),
        Command(phrases: ["close parenthesis", "close parentheses"], output: ")", absorbsBefore: false),
        Command(phrases: ["full stop", "period"], output: "."),
        Command(phrases: ["semicolon", "semi colon"], output: ";"),
        Command(phrases: ["colon"], output: ":"),
        Command(phrases: ["comma"], output: ","),
        Command(phrases: ["dash", "hyphen"], output: "-"),
    ]

    private static let stray = "[.,;:!?]"
    private static let open = "\u{E000}"
    private static let close = "\u{E001}"

    private static func regex(_ pattern: String) -> NSRegularExpression {
        // Patterns are fixed at build time; a bad one is a programming error.
        try! NSRegularExpression(pattern: pattern)
    }

    private static func literalPhrase(_ phrase: String) -> String {
        phrase.split(separator: " ")
            .map { NSRegularExpression.escapedPattern(for: String($0)) }
            .joined(separator: "[ \\t]+")
    }

    private static let malformedMedAsrParagraph = regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            ["{next} para}graph}", "{next para}graph}"].map(literalPhrase).joined(separator: "|") +
            ")(?![\\p{L}\\p{N}])"
    )

    private struct Rule {
        let phrase: String
        let literal: NSRegularExpression
        let braced: NSRegularExpression
        let spoken: NSRegularExpression
        let output: String
    }

    private static let endTag = regex("</?s>")
    private static let spaceBeforePunct = regex("[ \\t]+([,.;:?!)])")
    private static let spaceAfterOpenParen = regex("\\(\\s+")
    private static let spaceBeforeCloseParen = regex("\\s+\\)")
    private static let spaceAroundNewline = regex("[ \\t]*\\n[ \\t]*")
    private static let excessNewlines = regex("\\n{3,}")
    private static let excessSpaces = regex("[ \\t]{2,}")

    /// Clinical phrases where "colon" or "period" is a noun, not a command.
    private static let clinicalProtectedPhrases = regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            "(?:ascending|transverse|descending|sigmoid|right|left|proximal|distal|entire)\\s+colon" +
            "|colon\\s+(?:cancer|carcinoma|polyp|polyps|mass|lesion|biopsy|resection|wall|perforation|obstruction|stricture|diverticulosis|prep|preparation)" +
            "|(?:menstrual|recovery|postpartum|incubation|latent|refractory|observation|healing|time|follow[- ]up)\\s+period" +
            ")(?![\\p{L}\\p{N}])"
    )

    private static let rules: [Rule] = commands.flatMap { command -> [Rule] in
        let before = command.absorbsBefore ? "\(stray)*[ \\t]*" : ""
        let after = command.absorbsAfter ? "[ \\t]*\(stray)*" : ""
        return command.phrases.map { phrase in
            let escaped = NSRegularExpression.escapedPattern(for: phrase)
            return Rule(
                phrase: phrase,
                literal: regex("(?i)(?<![\\p{L}\\p{N}])literal\\s+\(escaped)(?![\\p{L}\\p{N}])"),
                braced: regex("(?i)[\\{\\[]\\s*\(escaped)\\s*[\\}\\]]"),
                spoken: regex("(?i)\(before)(?<![\\p{L}\\p{N}])\(literalPhrase(phrase))(?![\\p{L}\\p{N}])\(after)"),
                output: command.output
            )
        }
    }

    private static func replace(_ re: NSRegularExpression, in text: String, with template: String) -> String {
        re.stringByReplacingMatches(
            in: text, range: NSRange(text.startIndex..., in: text), withTemplate: template
        )
    }

    /// Replaces each match with a placeholder, remembering what it stood for.
    private static func protect(
        _ re: NSRegularExpression, in text: String, as value: (String) -> String,
        into words: inout [String]
    ) -> String {
        var result = ""
        var last = text.startIndex
        for match in re.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            guard let range = Range(match.range, in: text) else { continue }
            result += text[last..<range.lowerBound]
            result += "\(open)\(words.count)\(close)"
            words.append(value(String(text[range])))
            last = range.upperBound
        }
        return result + text[last...]
    }

    static func convert(_ raw: String) -> String {
        var text = replace(endTag, in: raw, with: "")
        text = replace(malformedMedAsrParagraph, in: text, with: "{next paragraph}")
        var protected: [String] = []

        // "literal period" keeps the word itself.
        for rule in rules {
            text = protect(rule.literal, in: text, as: { _ in rule.phrase }, into: &protected)
        }
        text = protect(clinicalProtectedPhrases, in: text, as: { $0 }, into: &protected)

        for rule in rules {
            let output = NSRegularExpression.escapedTemplate(for: rule.output)
            text = replace(rule.braced, in: text, with: " \(output) ")
            text = replace(rule.spoken, in: text, with: " \(output) ")
        }

        text = replace(spaceBeforePunct, in: text, with: "$1")
        text = replace(spaceAfterOpenParen, in: text, with: "(")
        text = replace(spaceBeforeCloseParen, in: text, with: ")")
        text = replace(spaceAroundNewline, in: text, with: "\n")
        text = replace(excessNewlines, in: text, with: "\n\n")
        text = replace(excessSpaces, in: text, with: " ")
        // A leading, trailing or standalone break is an explicit Enter: keep newlines.
        text = text.trimmingCharacters(in: CharacterSet.whitespaces)

        for (index, word) in protected.enumerated() {
            text = text.replacingOccurrences(of: "\(open)\(index)\(close)", with: word)
        }
        return text
    }
}
