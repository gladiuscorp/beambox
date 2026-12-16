package com.beambox.app.asr

import kotlin.math.exp
import kotlin.math.ln1p

/**
 * CTC prefix beam search over the pieces MedASR ranked highest in each frame,
 * scored against Google's medical language model and the word lexicon.
 *
 * Greedy decoding takes each frame's best piece on its own, so one weak frame
 * spells a word nobody has written — "beely" for "belly", "nittrates" for
 * "nitrites". Here each candidate spelling is also judged by how the medical
 * corpus spells words, which lets the runner-up piece win when the audio only
 * barely preferred the misspelling.
 *
 * The language model is trusted with spelling far more than with anything
 * else. The app transcribes every pause-delimited phrase on its own, and scored
 * as a whole sentence, a lone lowercase "no." is less likely to the model than
 * silence. Given a free hand it deleted short answers, turned "no" into "None",
 * and filled unclear phrases with "[unintelligible]", which its corpus uses as
 * a sentence of its own. So pieces that continue a word are weighed at
 * [SPELLING_WEIGHT], while word starts, punctuation and the phrase end, which
 * decide which words exist, get only [BOUNDARY_WEIGHT]. Whether anything was
 * said at all is never the language model's call: when the audio's best path
 * holds a word, so does the result. And a bracketed "unintelligible" or
 * "inaudible", a transcriptionist's note rather than dictation, is not written.
 *
 * The language model is Google's own n-gram, pruned by
 * `tools/build_medasr_lm.py`, and it knows how drug names and anatomy are
 * spelled even where the lexicon does not. The lexicon adds a small, fixed
 * preference for real words. A word that neither knows is still written when
 * the audio clearly says it, so a new drug name survives instead of turning
 * into a plausible wrong one.
 */
internal class MedAsrBeamSearch(
    private val tokenizer: MedAsrTokenizer,
    private val languageModel: MedAsrLanguageModel,
    private val lexicon: MedAsrLexicon?,
) {
    private val pieces = Array(tokenizer.size) { tokenizer.piece(it).orEmpty() }
    private val opensWord = BooleanArray(pieces.size) { pieces[it].firstOrNull() == MedAsrTokenizer.WORD_START }
    private val bodies = Array(pieces.size) { if (opensWord[it]) pieces[it].substring(1) else pieces[it] }
    /** Pieces that continue a word with letters, which the language model may respell. */
    private val spelling = BooleanArray(pieces.size) { !opensWord[it] && bodies[it].any(Char::isLetter) }
    private val speaks = BooleanArray(pieces.size) { bodies[it].any(Char::isLetterOrDigit) }

    data class DecodeResult(val text: String, val endState: Long)

    fun decode(alternatives: MedAsrAlternatives, hotwords: Set<String> = emptySet()): String =
        decodeWithState(alternatives, hotwords).text

    fun decodeWithState(
        alternatives: MedAsrAlternatives,
        hotwords: Set<String> = emptySet(),
        initialState: Long = languageModel.start,
        isFinalSegment: Boolean = true,
    ): DecodeResult {
        // With no word on the audio's own best path there is nothing to spell
        // better, and a search would only find the language model's favourite
        // filler for an empty phrase.
        val greedy = tokenizer.decode(alternatives.bestIds())
        if (!MedAsrTokenizer.speaks(greedy)) return DecodeResult(greedy, initialState)

        val startState = if (initialState != 0L) initialState else languageModel.start
        val search = Search(hotwords)
        var beams = listOf(
            Prefix(null, NO_PIECE, 0L, 0, false, startState, Word.EMPTY, 0.0).apply { blankEnding = 0.0 },
        )
        val candidates = IntArray(alternatives.perFrame)
        val candidateScores = DoubleArray(alternatives.perFrame)

        for (frame in 0 until alternatives.frames) {
            // Blank and the markers the transcript never shows all mean "emit nothing".
            var blank = NEG
            var count = 0
            val best = alternatives.logProb(frame, 0).toDouble()
            for (rank in 0 until alternatives.perFrame) {
                val id = alternatives.id(frame, rank)
                val logProb = alternatives.logProb(frame, rank).toDouble()
                if (id <= MedAsrTokenizer.UNKNOWN) {
                    blank = logAdd(blank, logProb)
                } else if (logProb >= best - CANDIDATE_MARGIN && id < pieces.size) {
                    candidates[count] = id
                    candidateScores[count] = logProb
                    count++
                }
            }

            if (count == 0) {
                // Blank-only frame: every beam stays on the same prefix with the same
                // additive blank log-prob, preserving beam order with zero allocations.
                if (blank > NEG) {
                    for (beam in beams) {
                        beam.blankEnding = logAdd(beam.blankEnding, beam.pieceEnding) + blank
                        beam.pieceEnding = NEG
                    }
                }
                continue
            }

            val next = LinkedHashMap<Prefix.Key, Prefix>()
            for (beam in beams) {
                val total = logAdd(beam.blankEnding, beam.pieceEnding)
                if (blank > NEG) {
                    val same = next.getOrPut(beam.key) { beam.copy() }
                    same.blankEnding = logAdd(same.blankEnding, total + blank)
                }
                for (c in 0 until count) {
                    val id = candidates[c]
                    val logProb = candidateScores[c]
                    val source = if (id == beam.piece) {
                        // A piece held across frames is spelled once; spelling
                        // it twice needs a blank between the two.
                        val same = next.getOrPut(beam.key) { beam.copy() }
                        same.pieceEnding = logAdd(same.pieceEnding, beam.pieceEnding + logProb)
                        beam.blankEnding
                    } else {
                        total
                    }
                    if (source <= NEG) continue
                    val key = beam.extendedKey(id)
                    val child = next.getOrPut(key) { search.extend(beam, id, key) }
                    child.pieceEnding = logAdd(child.pieceEnding, source + logProb)
                }
            }
            beams = next.values.sortedByDescending { it.total }.take(BEAM_WIDTH)
        }

        var best: Prefix? = null
        var bestScore = NEG
        for (beam in beams) {
            // Something was said, so the result must say something too.
            if (!beam.speaks) continue
            var score = beam.total + search.closeRun(beam.word.editable())
            if (isFinalSegment) {
                score += BOUNDARY_WEIGHT * search.languageModelScore(beam.languageModelState, MedAsrTokenizer.END)
            }
            if (score > bestScore) {
                best = beam
                bestScore = score
            }
        }
        return best?.let { DecodeResult(MedAsrTokenizer.render(it.text(pieces)), it.languageModelState) }
            ?: DecodeResult(greedy, startState)
    }

    /** Memoizes language model lookups, which repeat heavily within one utterance. */
    private inner class Search(val hotwords: Set<String>) {
        private val scores = HashMap<Long, Double>()
        val hotwordPrefixes: Set<String> = if (hotwords.isEmpty()) {
            emptySet()
        } else {
            HashSet<String>().apply {
                for (w in hotwords) {
                    for (len in 1..w.length) add(w.substring(0, len))
                }
            }
        }

        fun languageModelScore(state: Long, piece: Int): Double =
            scores.getOrPut((state shl PIECE_BITS) or piece.toLong()) { languageModel.score(state, piece) }

        fun extend(parent: Prefix, id: Int, key: Prefix.Key): Prefix {
            val word = parent.word.editable()
            val penalty = feed(word, bodies[id], opensWord[id], hotwords, hotwordPrefixes)
            var prior = parent.prior + penalty + PIECE_BONUS
            val weight = if (spelling[id]) SPELLING_WEIGHT else BOUNDARY_WEIGHT
            prior += weight * languageModelScore(parent.languageModelState, id)
            return Prefix(
                parent = parent,
                piece = id,
                pieceHash = key.pieceHash,
                pieceCount = key.pieceCount,
                speaks = parent.speaks || (speaks[id] && !word.notePaid),
                languageModelState = languageModel.next(parent.languageModelState, id),
                word = word.frozen(),
                prior = prior,
            )
        }

        fun closeRun(word: EditableWord): Double =
            closeRun(word, hotwords, followedByApostrophe = false)
    }

    // ---- lexicon ------------------------------------------------------------

    /** Penalty for spelling [body]; records the letters it adds in [word]. */
    private fun feed(
        word: EditableWord,
        body: String,
        opens: Boolean,
        hotwords: Set<String>,
        hotwordPrefixes: Set<String>,
    ): Double {
        var penalty = 0.0
        for (character in body) {
            when {
                character == '[' || character == '{' -> {
                    word.bracket = character
                    word.note = ""
                    word.notePaid = false
                }
                character == ']' || character == '}' -> {
                    word.bracket = NO_BRACKET
                    word.note = ""
                    word.notePaid = false
                }
                word.bracket != NO_BRACKET && !word.notePaid && character.isLetter() &&
                    word.note.length < NOTE_PREFIX -> {
                    word.note += character.lowercaseChar()
                    // MedASR puts uppercase section headers in square brackets
                    // and lowercase notes, so even a fragment such as "[un]"
                    // is caught at its first letter. Braces hold real commands
                    // such as {unquote} and {indent}; only the full note counts.
                    val lowercaseInSquare = word.bracket == '[' && word.note.length == 1 && character.isLowerCase()
                    if (word.note in NOTES || lowercaseInSquare) {
                        penalty -= NOTE_PENALTY
                        word.notePaid = true
                    }
                }
            }
        }
        if (opens) {
            penalty += closeRun(word, hotwords, followedByApostrophe = false)
            word.unknown = false
        }
        for (character in body) {
            if (!character.isLetterOrDigit()) {
                penalty += closeRun(word, hotwords, followedByApostrophe = (character == '\''))
                continue
            }
            if (word.letters == 0 && lexicon != null && !word.unknown) {
                word.first = 0
                word.last = lexicon.size - 1
            }
            val isDigit = character.isDigit()
            if (isDigit) word.hasDigit = true
            word.append(character.lowercaseChar())
            val isHotwordPrefix = hotwordPrefixes.isNotEmpty() && word.asString() in hotwordPrefixes
            if (hotwordPrefixes.isNotEmpty()) {
                if (isHotwordPrefix) {
                    if (word.letters >= 2) {
                        val targetBoost = minOf(HOTWORD_PREFIX_MAX, (word.letters - 1) * HOTWORD_PREFIX_STEP)
                        if (targetBoost > word.hotwordBoostPaid) {
                            penalty += targetBoost - word.hotwordBoostPaid
                            word.hotwordBoostPaid = targetBoost
                        }
                    }
                } else if (word.hotwordBoostPaid > 0.0) {
                    penalty -= word.hotwordBoostPaid
                    word.hotwordBoostPaid = 0.0
                }
            }
            if (lexicon == null || word.unknown || word.hasDigit) continue
            if (word.first >= 0) {
                val range = lexicon.startingWith(word.first..word.last, word.bytes, word.byteCount)
                word.first = range?.first ?: -1
                word.last = range?.last ?: -1
            }
            if (word.first < 0 && !isHotwordPrefix && word.letters >= MIN_CHECKED_LETTERS) {
                // No word in the lexicon or user vocabulary starts like this.
                penalty -= UNKNOWN_WORD_PENALTY
                word.unknown = true
            }
        }
        return penalty
    }

    /** Penalty for ending the current run of letters here; then starts a new run. */
    private fun closeRun(
        word: EditableWord,
        hotwords: Set<String>,
        followedByApostrophe: Boolean,
    ): Double {
        var penalty = 0.0
        if (word.letters > 0) {
            val spelled = if (hotwords.isNotEmpty() || followedByApostrophe) word.asString() else ""
            if (hotwords.isNotEmpty() && spelled in hotwords) {
                // Refund any unknown-word penalty if one had already been charged,
                // and top up any incremental prefix boost to the full HOTWORD_BONUS.
                if (word.unknown) penalty += UNKNOWN_WORD_PENALTY
                penalty += HOTWORD_BONUS - word.hotwordBoostPaid
            } else {
                // Refund any speculative prefix boost if the word did not complete a hotword.
                if (word.hotwordBoostPaid > 0.0) penalty -= word.hotwordBoostPaid
                if (followedByApostrophe && spelled in CONTRACTION_STEMS) {
                    // Contraction stems like "doesn" in "doesn't" are not standalone
                    // lexicon words; refund any early unknown-word penalty.
                    if (word.unknown) penalty += UNKNOWN_WORD_PENALTY
                } else if (lexicon != null && !word.unknown && !word.hasDigit &&
                    word.letters >= MIN_CHECKED_LETTERS &&
                    !(word.first >= 0 && lexicon.holdsWord(word.first..word.last, word.byteCount))
                ) {
                    penalty -= UNKNOWN_WORD_PENALTY
                    word.unknown = true
                }
            }
        }
        word.letters = 0
        word.byteCount = 0
        word.first = -1
        word.last = -1
        word.unknown = false
        word.hasDigit = false
        word.hotwordBoostPaid = 0.0
        return penalty
    }

    /** Where the run of letters being spelled sits in the lexicon, and any bracket it is in. */
    private class Word(
        val bytes: ByteArray,
        val letters: Int,
        val first: Int,
        val last: Int,
        val unknown: Boolean,
        val hasDigit: Boolean,
        val hotwordBoostPaid: Double,
        val bracket: Char,
        val note: String,
        val notePaid: Boolean,
    ) {
        fun editable() = EditableWord(
            bytes.copyOf(), bytes.size, letters, first, last, unknown,
            hasDigit, hotwordBoostPaid, bracket, note, notePaid,
        )

        companion object {
            val EMPTY = Word(ByteArray(0), 0, -1, -1, false, false, 0.0, NO_BRACKET, "", false)
        }
    }

    private class EditableWord(
        var bytes: ByteArray,
        var byteCount: Int,
        var letters: Int,
        /** Lexicon range of words starting with the run, or -1 when none does. */
        var first: Int,
        var last: Int,
        /** This word has already paid for not being in the lexicon. */
        var unknown: Boolean,
        /** True once this run contains a digit (alphanumeric codes skip lexicon penalty). */
        var hasDigit: Boolean,
        /** Speculative incremental hotword prefix boost paid so far for this run. */
        var hotwordBoostPaid: Double,
        /** The open '[' or '{' being spelled inside, or [NO_BRACKET]. */
        var bracket: Char,
        /** The first letters inside the bracket, enough to recognise a note. */
        var note: String,
        /** This bracket is a note and has paid for it; its letters are not speech. */
        var notePaid: Boolean,
    ) {
        fun append(character: Char) {
            val code = character.code
            if (code < 0x80) {
                if (byteCount + 1 > bytes.size) {
                    bytes = bytes.copyOf(maxOf(16, 2 * (byteCount + 1)))
                }
                bytes[byteCount++] = code.toByte()
            } else {
                val encoded = character.toString().toByteArray(Charsets.UTF_8)
                if (byteCount + encoded.size > bytes.size) {
                    bytes = bytes.copyOf(maxOf(16, 2 * (byteCount + encoded.size)))
                }
                encoded.copyInto(bytes, byteCount)
                byteCount += encoded.size
            }
            letters++
        }

        fun asString(): String = String(bytes, 0, byteCount, Charsets.UTF_8)

        fun frozen() = Word(
            bytes.copyOf(byteCount), letters, first, last, unknown,
            hasDigit, hotwordBoostPaid, bracket, note, notePaid,
        )
    }

    // ---- prefixes -----------------------------------------------------------

    /**
     * One token prefix so far. Only identical piece histories can share their
     * acoustic probabilities: different tokenizations of the same text can
     * have different language-model states and accumulated priors.
     */
    private class Prefix(
        val parent: Prefix?,
        val piece: Int,
        val pieceHash: Long,
        val pieceCount: Int,
        /** Holds a letter or digit, not just punctuation. */
        val speaks: Boolean,
        val languageModelState: Long,
        val word: Word,
        /** Everything the text has earned apart from the audio. */
        val prior: Double,
    ) {
        data class Key(val pieceHash: Long, val pieceCount: Int, val piece: Int)

        val key = Key(pieceHash, pieceCount, piece)

        /** Log probability of the audio so far, for paths ending in blank or in [piece]. */
        var blankEnding = NEG
        var pieceEnding = NEG

        val total: Double get() = logAdd(blankEnding, pieceEnding) + prior

        /** The same prefix, carried into the next frame with no audio yet. */
        fun copy() = Prefix(parent, piece, pieceHash, pieceCount, speaks, languageModelState, word, prior)

        fun extendedKey(id: Int): Key =
            Key(pieceHash * 1_000_003L + id + 1L, pieceCount + 1, id)

        fun text(pieces: Array<String>): String {
            val ids = ArrayList<Int>()
            var prefix: Prefix? = this
            while (prefix != null && prefix.piece != NO_PIECE) {
                ids += prefix.piece
                prefix = prefix.parent
            }
            return ids.asReversed().joinToString("") { pieces[it] }
        }
    }

    companion object {
        private const val NEG = -1e30
        private const val NO_PIECE = -1
        private const val PIECE_BITS = 10

        /** Transcripts kept per frame. Google reports its 6-gram results at 8. */
        private const val BEAM_WIDTH = 24

        /** Pieces this much less likely than the frame's best are not worth a branch. */
        private const val CANDIDATE_MARGIN = 12.0

        /** How much the language model counts against the audio when respelling a word, */
        private const val SPELLING_WEIGHT = 0.45

        /** and when judging where words start and end (helped by cross-segment LM state). */
        private const val BOUNDARY_WEIGHT = 0.22

        /** Offsets the language model's cost per piece, which would otherwise favour dropping words. */
        private const val PIECE_BONUS = 0.5

        /**
         * Nats a word must be worth before a word missing from the lexicon is
         * written. Small, because the lexicon misses real words too: this tips
         * near-ties toward real words without overruling clear audio.
         */
        private const val UNKNOWN_WORD_PENALTY = 2.0

        /** Reward for spelling a word from the user's vocabulary or corrections. */
        private const val HOTWORD_BONUS = 2.0

        /** Speculative per-character prefix boost keeping multi-piece hotwords alive in the beam. */
        private const val HOTWORD_PREFIX_STEP = 0.35
        private const val HOTWORD_PREFIX_MAX = 1.4

        /** One- and two-letter runs are abbreviations and units more often than errors. */
        private const val MIN_CHECKED_LETTERS = 3

        /** English contraction stems before an apostrophe (e.g. "doesn't", "isn't"). */
        private val CONTRACTION_STEMS = setOf(
            "ain", "aren", "couldn", "didn", "doesn", "don", "hadn", "hasn",
            "haven", "isn", "mustn", "needn", "shan", "shouldn", "wasn", "weren",
            "won", "wouldn",
        )

        private val WORD_RUN = Regex("[\\p{L}\\p{N}]+")

        /** Extracts lowercased word/alphanumeric tokens (2+ chars with at least one letter). */
        fun parseHotwords(vararg texts: String): Set<String> = buildSet {
            for (text in texts) {
                for (match in WORD_RUN.findAll(text)) {
                    val word = match.value.lowercase()
                    if (word.length >= 2 && word.any(Char::isLetter)) add(word)
                }
            }
        }

        /**
         * Opening letters of the bracketed notes a transcriptionist writes and
         * a dictating clinician never says: [unintelligible], [inaudible].
         */
        private val NOTES = setOf("unint", "inaud")
        private const val NOTE_PREFIX = 5
        private const val NOTE_PENALTY = 30.0
        private const val NO_BRACKET = '\u0000'

        private fun logAdd(a: Double, b: Double): Double {
            val high = maxOf(a, b)
            val low = minOf(a, b)
            if (low <= NEG) return high
            return high + ln1p(exp(low - high))
        }
    }
}
