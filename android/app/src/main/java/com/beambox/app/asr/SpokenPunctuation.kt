package com.beambox.app.asr

/** Converts explicit dictation commands without sending text to another model. */
object SpokenPunctuation {
    /**
     * [absorbsBefore]/[absorbsAfter] control how much of Whisper's *own* guessed
     * punctuation is swallowed by the command. Whisper hears "... daily period"
     * and writes "... daily period." — the trailing stop is its guess, not a
     * second sentence end. Without absorbing it, the command emits "." next to
     * Whisper's "." and the host types two periods.
     *
     * Break commands only absorb what follows: the stop before "new paragraph"
     * genuinely ends the previous sentence and must survive.
     */
    private data class Command(
        val phrases: List<String>,
        val output: String,
        val absorbsBefore: Boolean = true,
        val absorbsAfter: Boolean = true,
    )

    private val commands = listOf(
        Command(listOf("new paragraph", "paragraph break"), "\n\n", absorbsBefore = false),
        Command(listOf("next paragraph", "new line", "next line", "newline", "line break"), "\n", absorbsBefore = false),
        Command(listOf("question mark"), "?"),
        Command(listOf("exclamation mark", "exclamation point"), "!"),
        Command(listOf("open parenthesis", "open parentheses"), "(", absorbsBefore = false),
        Command(listOf("close parenthesis", "close parentheses"), ")", absorbsBefore = false),
        Command(listOf("full stop", "period"), "."),
        Command(listOf("semicolon", "semi colon"), ";"),
        Command(listOf("colon"), ":"),
        Command(listOf("comma"), ","),
        Command(listOf("dash", "hyphen"), "-"),
    )

    /** Punctuation Whisper adds on its own, which a command may absorb. */
    private const val STRAY = "[.,;:!?]"

    /** Words may be separated by more than one space in a raw transcription. */
    private fun literalPhrase(phrase: String): String =
        phrase.split(" ").joinToString("[ \\t]+") { Regex.escape(it) }

    // These exact malformed annotations occur in MedASR's training corpus.
    // Normalize only the known variants, rather than stripping braces from
    // arbitrary dictated text. The normal command rules then insert one Enter.
    private val malformedMedAsrParagraph = Regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            listOf("{next} para}graph}", "{next para}graph}").joinToString("|") { literalPhrase(it) } +
            ")(?![\\p{L}\\p{N}])",
    )

    private data class CompiledRule(
        val phrase: String,
        val literal: Regex,
        val braced: Regex,
        val spoken: Regex,
        val output: String,
    )

    private val endTag = Regex("</?s>")
    private val spaceBeforePunct = Regex("[ \\t]+([,.;:?!)])")
    private val spaceAfterOpenParen = Regex("\\(\\s+")
    private val spaceBeforeCloseParen = Regex("\\s+\\)")
    private val spaceAroundNewline = Regex("[ \\t]*\\n[ \\t]*")
    private val excessNewlines = Regex("\\n{3,}")
    private val excessSpaces = Regex("[ \\t]{2,}")

    /**
     * Common clinical phrases where "colon" or "period" is an anatomical or
     * medical noun rather than a spoken punctuation command.
     */
    private val clinicalProtectedPhrases = Regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            "(?:ascending|transverse|descending|sigmoid|right|left|proximal|distal|entire)\\s+colon" +
            "|colon\\s+(?:cancer|carcinoma|polyp|polyps|mass|lesion|biopsy|resection|wall|perforation|obstruction|stricture|diverticulosis|prep|preparation)" +
            "|(?:menstrual|recovery|postpartum|incubation|latent|refractory|observation|healing|time|follow[- ]up)\\s+period" +
            ")(?![\\p{L}\\p{N}])",
    )

    private val compiledRules: List<CompiledRule> = commands.flatMap { command ->
        val before = if (command.absorbsBefore) "$STRAY*[ \\t]*" else ""
        val after = if (command.absorbsAfter) "[ \\t]*$STRAY*" else ""
        command.phrases.map { phrase ->
            CompiledRule(
                phrase = phrase,
                literal = Regex("(?i)(?<![\\p{L}\\p{N}])literal\\s+${Regex.escape(phrase)}(?![\\p{L}\\p{N}])"),
                // Android's ICU regex parser requires a literal closing brace
                // to be escaped. The desktop JVM accepts the unescaped form,
                // which made this device-only crash easy to miss. MedASR writes
                // these markers in braces, and now and then in square brackets.
                braced = Regex("(?i)[\\{\\[]\\s*${Regex.escape(phrase)}\\s*[\\}\\]]"),
                // Only horizontal space is absorbed around the command: \s would
                // let a later command eat the newlines an earlier one inserted.
                spoken = Regex("(?i)$before(?<![\\p{L}\\p{N}])${literalPhrase(phrase)}(?![\\p{L}\\p{N}])$after"),
                output = command.output,
            )
        }
    }

    fun convert(raw: String): String {
        var text = endTag.replace(raw, "")
        text = malformedMedAsrParagraph.replace(text, "{next paragraph}")
        val protectedWords = mutableListOf<String>()

        // "literal period" is the escape hatch for clinical sentences where
        // the word itself is intended (for example, "menstrual period").
        for (rule in compiledRules) {
            text = rule.literal.replace(text) {
                val index = protectedWords.size
                protectedWords += rule.phrase
                "${index}"
            }
        }

        // Preserve unambiguous clinical phrases (e.g. "ascending colon", "menstrual period")
        // without requiring the speaker to remember "literal".
        text = clinicalProtectedPhrases.replace(text) { match ->
            val index = protectedWords.size
            protectedWords += match.value
            "${index}"
        }

        for (rule in compiledRules) {
            text = rule.braced.replace(text, " ${rule.output} ")
            text = rule.spoken.replace(text, " ${rule.output} ")
        }

        text = spaceBeforePunct.replace(text, "$1")
        text = spaceAfterOpenParen.replace(text, "(")
        text = spaceBeforeCloseParen.replace(text, ")")
        text = spaceAroundNewline.replace(text, "\n")
        text = excessNewlines.replace(text, "\n\n")
        text = excessSpaces.replace(text, " ")
            // A leading, trailing, or standalone break is an explicit Enter.
            .trim { it.isWhitespace() && it != '\n' }

        protectedWords.forEachIndexed { index, word ->
            text = text.replace("${index}", word)
        }
        return text
    }
}
