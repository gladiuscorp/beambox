package com.beambox.app.asr

import android.util.Log

/**
 * Rewrites words that do not exist, using the pieces the model ranked second.
 *
 * Greedy CTC picks the best piece for every frame on its own, out of a
 * 512-piece vocabulary that has to spell "belly" as `▁be` + `l` + `ly`. One
 * weak frame therefore produces a word no one has ever written — "beely". The
 * right piece is usually still in the frame's top few, so for a word the
 * lexicon does not know, this searches those alternatives for the best spelling
 * that is a real word, and keeps it only when the audio supports it nearly as
 * well as what was dictated.
 *
 * A word the search cannot place — a drug name, a surname, an abbreviation —
 * is left exactly as it came out. In medical dictation a plausible wrong word
 * is far more dangerous than a visibly broken one, so the bar for replacing
 * anything is deliberately high, and every decision is logged for tuning.
 */
internal class MedAsrWordRepair(
    private val tokenizer: MedAsrTokenizer,
    private val lexicon: MedAsrLexicon,
) {
    init {
        // Hypotheses are deduplicated by a packed key that gives each end of a
        // lexicon range 21 bits.
        require(lexicon.size < (1 shl 21)) { "Lexicon of ${lexicon.size} words is too large" }
    }

    fun decode(alternatives: MedAsrAlternatives): String {
        val emissions = tokenizer.emissions(alternatives.bestIds())
        val text = StringBuilder()
        var start = 0
        while (start < emissions.size) {
            var end = start + 1
            while (end < emissions.size && !startsWord(emissions[end])) end++
            appendWord(text, emissions, start, end, alternatives)
            start = end
        }
        return MedAsrTokenizer.render(text.toString())
    }

    private fun appendWord(
        into: StringBuilder,
        emissions: List<MedAsrTokenizer.Emission>,
        start: Int,
        end: Int,
        alternatives: MedAsrAlternatives,
    ) {
        // Quotes and full stops are pieces of their own. They bracket the word
        // without being part of it, so they stay out of both the lexicon lookup
        // and the frames the search is allowed to respell.
        var first = start
        while (first < end && !hasLetter(emissions[first].text)) first++
        var last = end
        while (last > first && !hasLetter(emissions[last - 1].text)) last--

        for (index in start until first) into.append(emissions[index].text)
        if (first < last) {
            val spelled = spelling(emissions, first, last)
            // A piece is emitted at the frame it spikes on, so a different
            // spelling may need to start a little earlier. The window reaches
            // back into the quiet before the word, but never into the word
            // before it, and never so far that a pause becomes the search.
            val previous = if (first > 0) emissions[first - 1].endFrame else 0
            val following = if (last < emissions.size) emissions[last].frame else alternatives.frames
            val spanStart = maxOf(previous, emissions[first].frame - MARGIN_FRAMES)
            val spanEnd = minOf(following, emissions[last - 1].endFrame + MARGIN_FRAMES)
            val repaired = repair(spelled, spanStart, spanEnd, alternatives)
            if (startsWord(emissions[first])) into.append(MedAsrTokenizer.WORD_START)
            into.append(repaired ?: spelled)
        }
        for (index in last until end) into.append(emissions[index].text)
    }

    /**
     * The best real word the frames between [spanStart] and [spanEnd] can spell,
     * or null to keep what was dictated.
     */
    private fun repair(
        spelled: String,
        spanStart: Int,
        spanEnd: Int,
        alternatives: MedAsrAlternatives,
    ): String? {
        val dictated = spelled.lowercase().toByteArray(Charsets.UTF_8)
        if (dictated.size > MAX_WORD_BYTES) return null
        if (lexicon.contains(dictated, dictated.size)) return null
        if (spanEnd - spanStart !in 1..MAX_SPAN_FRAMES) return null

        var beam = listOf(Hypothesis(lexicon.everything(), ByteArray(0), NO_PIECE, 0f, ""))
        for (frame in spanStart until spanEnd) {
            val reached = HashMap<Long, Hypothesis>(BEAM_WIDTH * 2)
            for (hypothesis in beam) {
                for (rank in 0 until alternatives.perFrame) {
                    val extended = extend(
                        hypothesis,
                        alternatives.id(frame, rank),
                        alternatives.logProb(frame, rank),
                    ) ?: continue
                    val best = reached[extended.key]
                    if (best == null || extended.score > best.score) reached[extended.key] = extended
                }
            }
            if (reached.isEmpty()) return null
            beam = reached.values.sortedByDescending { it.score }.take(BEAM_WIDTH)
        }

        val candidate = beam
            .filter { lexicon.holdsWord(it.range, it.prefix.size) }
            .maxByOrNull { it.score + FREQUENCY_WEIGHT * (255 - lexicon.rank(it.range)) / 255f }
            ?: return null
        if (candidate.text.equals(spelled, ignoreCase = true)) return null

        var dictatedScore = 0f
        for (frame in spanStart until spanEnd) dictatedScore += alternatives.logProb(frame, 0)
        val gap = dictatedScore - candidate.score
        val verdict = if (gap <= MAX_ACOUSTIC_GAP) "repaired" else "kept"
        Log.d(
            "beambox-medasr",
            "%s \"%s\" -> \"%s\" (gap %.2f over %d frames)".format(
                verdict, spelled, candidate.text, gap, spanEnd - spanStart,
            ),
        )
        return candidate.text.takeIf { gap <= MAX_ACOUSTIC_GAP }
    }

    /** One frame of one hypothesis, or null when this piece cannot continue it. */
    private fun extend(hypothesis: Hypothesis, id: Int, logProb: Float): Hypothesis? {
        // A piece held across frames is one piece; a blank only separates them.
        if (id == hypothesis.lastId) return hypothesis.extended(logProb, id)
        if (id in MedAsrTokenizer.BLANK..MedAsrTokenizer.END) return hypothesis.extended(logProb, id)
        if (id == MedAsrTokenizer.UNKNOWN) return null

        val piece = tokenizer.piece(id) ?: return null
        val opensWord = piece.first() == MedAsrTokenizer.WORD_START
        val body = if (opensWord) piece.substring(1) else piece
        // Exactly one word comes out: the first piece opens it, the rest do not.
        if (body.isEmpty() || opensWord != hypothesis.prefix.isEmpty()) return null
        if (!body.all { it.isLetter() || it in WORD_PUNCTUATION }) return null

        val addition = body.lowercase().toByteArray(Charsets.UTF_8)
        if (hypothesis.prefix.size + addition.size > MAX_WORD_BYTES) return null
        val prefix = hypothesis.prefix + addition
        val range = lexicon.startingWith(hypothesis.range, prefix, prefix.size) ?: return null
        return Hypothesis(range, prefix, id, hypothesis.score + logProb, hypothesis.text + body)
    }

    private fun spelling(
        emissions: List<MedAsrTokenizer.Emission>,
        first: Int,
        last: Int,
    ): String = buildString {
        for (index in first until last) append(emissions[index].text)
    }.removePrefix(MedAsrTokenizer.WORD_START.toString())

    private fun startsWord(emission: MedAsrTokenizer.Emission): Boolean =
        emission.text.firstOrNull() == MedAsrTokenizer.WORD_START

    private fun hasLetter(text: String): Boolean = text.any { it.isLetter() }

    private class Hypothesis(
        val range: IntRange,
        val prefix: ByteArray,
        val lastId: Int,
        val score: Float,
        val text: String,
    ) {
        /** Two hypotheses are the same state when these four agree. */
        val key: Long = (range.first.toLong() shl 43) or
            (range.last.toLong() shl 22) or
            (prefix.size.toLong() shl 16) or
            (lastId + 1).toLong()

        fun extended(logProb: Float, id: Int) =
            Hypothesis(range, prefix, id, score + logProb, text)
    }

    private companion object {
        const val BEAM_WIDTH = 32
        const val MAX_WORD_BYTES = 32
        /** Roughly a third of a second of slack at each end of a word. */
        const val MARGIN_FRAMES = 8
        /** No dictated word is four seconds long; a longer span is a bad split. */
        const val MAX_SPAN_FRAMES = 96
        const val NO_PIECE = -1
        const val WORD_PUNCTUATION = "-'."

        /**
         * How much less likely than the dictated spelling a real word may be
         * before the dictation is kept instead. These are natural logs, so 5 is
         * roughly "150 times less likely" — which one weak frame covers easily
         * and a genuinely different word does not. Raise it to correct more and
         * risk more. Every decision prints to `adb logcat -s beambox-medasr`,
         * with the gap it was judged on, so this can be tuned on real audio.
         */
        const val MAX_ACOUSTIC_GAP = 5.0f

        /** Breaks ties toward words the corpus actually uses. */
        const val FREQUENCY_WEIGHT = 1.0f
    }
}
