package com.beambox.app.ui

/**
 * A word the recognizer keeps getting wrong, and what was meant. With [before] or
 * [after] set it only applies next to that word, so "back" can become "VAC" in
 * "back dressing" while "lower back pain" is left alone. Matching ignores case;
 * [heard] and the context words are stored lowercase.
 */
data class Correction(
    val heard: String,
    val meant: String,
    val before: String = "",
    val after: String = "",
) {
    val hasContext: Boolean get() = before.isNotEmpty() || after.isNotEmpty()

    /** How the fix reads in a sentence: "back dressing → VAC dressing". */
    val label: String get() = "${inContext(heard)} → ${inContext(meant)}"

    private fun inContext(middle: String) =
        listOf(before, middle, after).filter { it.isNotEmpty() }.joinToString(" ")
}

/**
 * Learns fixes from the user's own edits to the transcript, and applies them to
 * later transcriptions.
 *
 * A learned single-word fix is tied to a neighbouring word. The words MedASR
 * mishears are mostly ones it confuses with a common word — "VAC" with "back" —
 * and swapping that word everywhere would corrupt every sentence that really
 * says it. A fix the user types in Settings applies wherever they say.
 *
 * Fixes are saved without asking, so an edit that changes what was meant
 * rather than how it was heard must not become one: "left" corrected to
 * "right" is a misspoken side, and learning it would silently flip every
 * later "left".
 */
internal object Corrections {
    /** An edit longer than this is a rewrite, not a misheard word. */
    private const val MAX_WORDS = 3
    /** Past this the word-by-word comparison costs too much; such edits are rewrites anyway. */
    private const val MAX_CHANGED_TOKENS = 400

    private val whitespace = Regex("\\s+")
    private val edges = Regex("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$")

    /** Words whose correction changes the meaning; edits touching them are never learned. */
    private val meaningWords = setOf(
        "left", "right", "bilateral", "upper", "lower", "anterior", "posterior", "medial",
        "lateral", "proximal", "distal", "no", "not", "yes", "denies", "without", "with",
        "positive", "negative", "normal", "abnormal", "increase", "increased", "decrease",
        "decreased", "high", "low", "before", "after", "above", "below", "mild", "moderate",
        "severe", "acute", "chronic", "he", "she", "him", "her", "his", "hers",
    )

    /** Too common to make a fix specific when the other side has a better neighbour. */
    private val weakNeighbours = setOf(
        "a", "an", "the", "and", "or", "of", "to", "in", "on", "at", "for", "with", "is",
        "was", "are", "be", "his", "her", "their", "my", "your", "this", "that", "it",
    )

    /** Builds a rule from free text, or null when there is nothing to change. */
    fun create(heard: String, meant: String, before: String = "", after: String = ""): Correction? {
        val h = words(heard).joinToString(" ").lowercase()
        val m = words(meant).joinToString(" ")
        if (h.isEmpty() || m.isEmpty() || h == m) return null
        return Correction(
            heard = h,
            meant = m,
            before = words(before).joinToString(" ").lowercase(),
            after = words(after).joinToString(" ").lowercase(),
        )
    }

    /** Adds [rule], replacing any rule for the same words in the same place. */
    fun add(rules: List<Correction>, rule: Correction): List<Correction> =
        rules.filterNot { it.heard == rule.heard && it.before == rule.before && it.after == rule.after } + rule

    fun apply(text: String, rules: List<Correction>): String {
        if (rules.isEmpty() || text.isEmpty()) return text
        var out = text
        // A rule tied to a neighbour goes first, so a broad rule for the same
        // word cannot rewrite it into something the narrow rule no longer finds.
        for (rule in rules.sortedByDescending { it.hasContext }) {
            out = pattern(rule).replace(out) { m ->
                m.groupValues[1] + matchCase(m.groupValues[2], rule.meant) + m.groupValues[3]
            }
        }
        return out
    }

    /**
     * The fixes in going from [heard] — the transcript as the model produced it —
     * to [sent], the text the user kept. Additions, deletions, case-only changes,
     * numbers, words in [meaningWords] and rewrites of more than a few words are
     * not learned: none of them is a word the model keeps mishearing.
     */
    fun learn(heard: String, sent: String): List<Correction> {
        val old = tokens(heard)
        val new = tokens(sent)
        var prefix = 0
        while (prefix < old.size && prefix < new.size && old[prefix].key == new[prefix].key) prefix++
        var suffix = 0
        while (suffix < old.size - prefix && suffix < new.size - prefix &&
            old[old.size - 1 - suffix].key == new[new.size - 1 - suffix].key
        ) suffix++
        val a = old.subList(prefix, old.size - suffix)
        val b = new.subList(prefix, new.size - suffix)
        if (a.isEmpty() || b.isEmpty() || a.size > MAX_CHANGED_TOKENS || b.size > MAX_CHANGED_TOKENS) {
            return emptyList()
        }

        return hunks(a, b)
            .mapNotNull { (oldFrom, oldTo, newFrom, newTo) ->
                suggest(old, prefix + oldFrom, prefix + oldTo, new.subList(prefix + newFrom, prefix + newTo))
            }
            .distinct()
    }

    fun encode(rules: List<Correction>): String =
        rules.joinToString("\n") { listOf(it.heard, it.meant, it.before, it.after).joinToString("\t") }

    fun decode(stored: String): List<Correction> = stored.lineSequence()
        .mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 2) null else create(f[0], f[1], f.getOrElse(2) { "" }, f.getOrElse(3) { "" })
        }
        .toList()

    // ---- matching -----------------------------------------------------------

    private fun pattern(rule: Correction): Regex {
        // Spaces and tabs only: a newline is a dictated Enter and must survive.
        fun phrase(s: String) = s.split(' ').joinToString("[ \\t]+") { Regex.escape(it) }
        val before = if (rule.before.isEmpty()) "" else phrase(rule.before) + "[ \\t]+"
        val after = if (rule.after.isEmpty()) "" else "[ \\t]+" + phrase(rule.after)
        // Hyphens join words, so "back-up" is not "back".
        return Regex(
            "(?<![\\p{L}\\p{N}-])($before)(${phrase(rule.heard)})($after)(?![\\p{L}\\p{N}-])",
            RegexOption.IGNORE_CASE,
        )
    }

    /** Keeps a sentence-initial capital; never lowercases the user's own capitals, such as "VAC". */
    private fun matchCase(found: String, meant: String): String =
        if (found.first().isUpperCase() && meant.first().isLowerCase()) {
            meant.replaceFirstChar { it.uppercase() }
        } else meant

    // ---- learning -----------------------------------------------------------

    private class Token(val raw: String) {
        val word = raw.replace(edges, "")
        /** Punctuation-only tokens compare as themselves. */
        val key = word.lowercase().ifEmpty { raw }
    }

    private data class Hunk(val oldFrom: Int, val oldTo: Int, val newFrom: Int, val newTo: Int)

    private fun tokens(text: String) = text.split(whitespace).filter { it.isNotEmpty() }.map(::Token)

    private fun words(text: String) = text.split(whitespace).map { it.replace(edges, "") }.filter { it.isNotEmpty() }

    /** Runs of words that differ, aligned by a longest common subsequence. */
    private fun hunks(a: List<Token>, b: List<Token>): List<Hunk> {
        // common[i][j] = longest common subsequence of a[i..] and b[j..].
        val common = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            common[i][j] = if (a[i].key == b[j].key) common[i + 1][j + 1] + 1
            else maxOf(common[i + 1][j], common[i][j + 1])
        }
        val out = mutableListOf<Hunk>()
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            if (i < a.size && j < b.size && a[i].key == b[j].key) { i++; j++; continue }
            val i0 = i
            val j0 = j
            while ((i < a.size || j < b.size) && !(i < a.size && j < b.size && a[i].key == b[j].key)) {
                if (j >= b.size || (i < a.size && common[i + 1][j] >= common[i][j + 1])) i++ else j++
            }
            out += Hunk(i0, i, j0, j)
        }
        return out
    }

    private fun suggest(old: List<Token>, from: Int, to: Int, replacement: List<Token>): Correction? {
        val replaced = old.subList(from, to)
        val heard = replaced.map { it.word }.filter { it.isNotEmpty() }
        val meant = replacement.map { it.word }.filter { it.isNotEmpty() }
        if (heard.isEmpty() || meant.isEmpty() || heard.size > MAX_WORDS || meant.size > MAX_WORDS) return null
        // A changed number is a corrected value, not a mishearing to repeat.
        if (heard.any { w -> w.any(Char::isDigit) }) return null
        if ((heard + meant).any { it.lowercase() in meaningWords }) return null
        val bare = create(heard.joinToString(" "), meant.joinToString(" ")) ?: return null
        if (heard.size > 1) return bare

        // A neighbour only counts when nothing but a space separates it.
        val right = old.getOrNull(to)?.takeIf {
            replaced.last().raw.last().isLetterOrDigit() && it.raw.first().isLetterOrDigit()
        }?.word?.lowercase()
        val left = old.getOrNull(from - 1)?.takeIf {
            it.raw.last().isLetterOrDigit() && replaced.first().raw.first().isLetterOrDigit()
        }?.word?.lowercase()
        val useRight = right != null && (right !in weakNeighbours || left == null || left in weakNeighbours)
        return when {
            useRight -> bare.copy(after = right!!)
            left != null -> bare.copy(before = left)
            else -> bare
        }
    }
}
