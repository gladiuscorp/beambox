package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class MedAsrBeamSearchTest {

    // Specials first, then pieces that spell "belly" one way and "beely" the
    // other, and a drug name no model here has heard of.
    private val tokenizer = MedAsrTokenizer(
        listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁be", "l", "ly", "e", ".", "▁ap", "ix", "aban"),
    )
    private val lexicon = lexiconOf("be" to 20, "bell" to 10, "belly" to 0, "sat" to 30)

    // A corpus that has written "belly" often and "beely" never.
    private val languageModel = languageModelOf(
        order = 3,
        vocabulary = 12,
        unknown = -8f,
        ngrams = mapOf(
            listOf(1) to (0f to -1f),
            listOf(2) to (-2f to 0f),
            listOf(4) to (-2f to -0.5f),
            listOf(5) to (-3f to -0.5f),
            listOf(6) to (-3f to -0.5f),
            listOf(7) to (-3f to -0.5f),
            listOf(8) to (-3f to -0.5f),
            listOf(9) to (-4f to 0f),
            listOf(10) to (-4f to 0f),
            listOf(11) to (-4f to 0f),
            listOf(1, 4) to (-0.5f to -0.5f),
            listOf(4, 5) to (-0.2f to -0.5f),
            listOf(5, 6) to (-0.1f to -0.5f),
            listOf(6, 2) to (-0.5f to 0f),
            listOf(6, 8) to (-1f to 0f),
            listOf(1, 4, 5) to (-0.1f to 0f),
            listOf(4, 5, 6) to (-0.05f to 0f),
        ),
    )

    private val search = MedAsrBeamSearch(tokenizer, languageModel, lexicon)

    @Test
    fun theRunnerUpSpellingWinsWhenTheAudioBarelyPreferredANonWord() {
        // The frame that emitted "e" ranked "l" a close second.
        val text = search.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.7f, 5 to -1.2f),
                listOf(6 to -0.1f, 0 to -2.5f),
                listOf(0 to -0.1f, 8 to -3.0f),
            ),
        )
        assertEquals("belly", text)
    }

    @Test
    fun clearAudioOverrulesTheLanguageModel() {
        val text = search.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.01f, 5 to -11.5f),
                listOf(6 to -0.1f, 0 to -2.5f),
                listOf(0 to -0.1f, 8 to -3.0f),
            ),
        )
        assertEquals("beely", text)
    }

    @Test
    fun aDrugNameNoModelKnowsIsStillWrittenWhenTheAudioIsClear() {
        val text = search.decode(
            framesOf(
                listOf(9 to -0.1f, 4 to -3.0f),
                listOf(10 to -0.05f, 0 to -6.0f),
                listOf(11 to -0.05f, 0 to -6.0f),
                listOf(0 to -0.1f, 8 to -3.0f),
            ),
        )
        assertEquals("apixaban", text)
    }

    @Test
    fun punctuationAndRepeatedWordsSurvive() {
        val frames = mutableListOf<List<Pair<Int, Float>>>()
        repeat(2) {
            frames += listOf(4 to -0.1f, 0 to -3.0f)
            frames += listOf(5 to -0.1f, 0 to -3.0f)
            frames += listOf(5 to -0.1f, 0 to -3.0f) // held: still one "l"
            frames += listOf(6 to -0.1f, 0 to -3.0f)
            frames += listOf(0 to -0.1f, 6 to -3.0f)
        }
        frames += listOf(8 to -0.1f, 0 to -3.0f)
        assertEquals("belly belly.", search.decode(framesOf(*frames.toTypedArray())))
    }

    @Test
    fun unknownPiecesAndSentenceMarkersNeverReachTheText() {
        val text = search.decode(
            framesOf(
                listOf(3 to -0.1f, 4 to -3.0f),
                listOf(4 to -0.1f, 0 to -3.0f),
                listOf(5 to -0.1f, 0 to -3.0f),
                listOf(6 to -0.1f, 0 to -3.0f),
                listOf(2 to -0.1f, 0 to -3.0f),
            ),
        )
        assertEquals("belly", text)
    }

    @Test
    fun worksWithoutALexicon() {
        val text = MedAsrBeamSearch(tokenizer, languageModel, lexicon = null).decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.7f, 5 to -1.2f),
                listOf(6 to -0.1f, 0 to -2.5f),
            ),
        )
        assertEquals("belly", text)
    }

    @Test
    fun differentPieceHistoriesWithTheSameTextKeepTheirLanguageModelScores() {
        val pieces = MedAsrTokenizer(listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁a", "b", "▁ab", "c", "d", "e"))
        val model = languageModelOf(
            order = 3,
            vocabulary = 10,
            unknown = -2f,
            ngrams = mapOf(
                listOf(5, 7) to (-2f to 0f),
                listOf(6, 7) to (-2f to 0f),
                listOf(5, 7, 8) to (-20f to 0f),
                listOf(5, 7, 9) to (-2f to 0f),
                listOf(6, 7, 8) to (0f to 0f),
                listOf(6, 7, 9) to (-20f to 0f),
            ),
        )
        val text = MedAsrBeamSearch(pieces, model, null).decode(
            framesOf(
                listOf(4 to -0.1f, 6 to -0.8f),
                listOf(5 to -0.1f, 0 to -0.2f),
                listOf(7 to 0f, 0 to -30f),
                listOf(8 to 0f, 9 to -0.1f),
            ),
        )
        assertEquals("abcd", text)
    }

    @Test
    fun theLanguageModelNeverDecidesThatNothingWasSaid() {
        // A model to which a lone word is far less likely than silence.
        val quiet = languageModelOf(
            order = 2,
            vocabulary = 12,
            unknown = -20f,
            ngrams = mapOf(listOf(1, 2) to (-0.1f to 0f)),
        )
        val search = MedAsrBeamSearch(tokenizer, quiet, lexicon)
        assertEquals(
            "be",
            search.decode(framesOf(listOf(4 to -0.5f, 0 to -1.0f), listOf(0 to -0.1f, 4 to -3.0f))),
        )
        // Nor can it conjure a word where the audio heard none.
        assertEquals(
            "",
            search.decode(framesOf(listOf(0 to -0.5f, 4 to -1.0f), listOf(0 to -0.1f, 4 to -3.0f))),
        )
    }

    // Pieces that spell the note transcribers write for audio they cannot make out.
    private val noteTokenizer = MedAsrTokenizer(
        listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁[", "un", "in", "t", "ell", "ig", "ible", "]", "▁yes", ".", "▁un"),
    )

    /** A corpus that writes "[unintelligible]" constantly, as MedASR's does. */
    private val noteModel = languageModelOf(
        order = 2,
        vocabulary = 15,
        unknown = -10f,
        ngrams = (4..10).associate { listOf(it, it + 1) to (-0.1f to 0f) } + mapOf(
            listOf(1, 4) to (-0.1f to 0f),
            listOf(11, 2) to (-0.1f to 0f),
            listOf(1, 12) to (-1f to 0f),
            listOf(12, 2) to (-0.5f to 0f),
        ),
    )

    @Test
    fun theLanguageModelCannotTurnAWordIntoATranscribersNote() {
        // Every note piece is a close runner-up, and the model loves the note:
        // without the ban it would outscore the word that was said.
        val frames = mutableListOf(listOf(12 to -0.4f, 4 to -1.1f))
        for (piece in 5..11) frames += listOf(0 to -0.6f, piece to -0.9f)
        val text = MedAsrBeamSearch(noteTokenizer, noteModel, null).decode(framesOf(*frames.toTypedArray()))
        assertEquals("yes", text)
    }

    @Test
    fun aPhraseHeardOnlyAsANoteComesOutEmpty() {
        val frames = mutableListOf(listOf(4 to -0.2f, 0 to -2.0f))
        for (piece in 5..11) frames += listOf(piece to -0.2f, 0 to -2.0f)
        frames += listOf(0 to -0.1f, 13 to -3.0f)
        val text = MedAsrBeamSearch(noteTokenizer, noteModel, null).decode(framesOf(*frames.toTypedArray()))
        assertEquals("", MedAsrTokenizer.withoutNotes(text))
    }

    @Test
    fun theWordItselfIsWrittenWhenItIsDictated() {
        val frames = mutableListOf(listOf(14 to -0.1f, 0 to -3.0f))
        for (piece in 6..10) frames += listOf(piece to -0.1f, 0 to -3.0f)
        val text = MedAsrBeamSearch(noteTokenizer, noteModel, null).decode(framesOf(*frames.toTypedArray()))
        assertEquals("unintelligible", text)
    }

    @Test
    fun hotwordsTipNearTiesTowardUserVocabulary() {
        // Without hotwords, the LM + unknown-word penalty (~5.0 nats) outweighs
        // the 3.4-nat acoustic preference for "e", so lexicon word "belly" wins.
        // With "beely" in the user's vocabulary, it skips the unknown-word penalty
        // and gets HOTWORD_BONUS, so "beely" wins.
        val frames = framesOf(
            listOf(4 to -0.1f, 9 to -3.0f),
            listOf(0 to -0.2f, 5 to -2.0f),
            listOf(7 to -0.1f, 5 to -3.5f),
            listOf(6 to -0.1f, 0 to -2.5f),
            listOf(0 to -0.1f, 8 to -3.0f),
        )
        assertEquals("belly", search.decode(frames))
        assertEquals("beely", search.decode(frames, hotwords = setOf("beely")))
    }

    @Test
    fun contractionsAreNotPenalizedAsUnknownWords() {
        val contractionTokenizer = MedAsrTokenizer(
            listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁does", "n", "'", "t", "▁dose"),
        )
        val contractionLexicon = lexiconOf("does" to 20, "dose" to 10)
        val flatLm = languageModelOf(
            order = 2,
            vocabulary = 9,
            unknown = -2f,
            ngrams = emptyMap(),
        )
        val contractionSearch = MedAsrBeamSearch(contractionTokenizer, flatLm, contractionLexicon)
        // "doesn't" vs "dose": slightly stronger audio for "doesn't" should survive
        // without paying UNKNOWN_WORD_PENALTY on "doesn".
        val text = contractionSearch.decode(
            framesOf(
                listOf(4 to -0.5f, 8 to -0.8f),
                listOf(5 to -0.4f, 0 to -0.9f),
                listOf(6 to -0.4f, 0 to -0.9f),
                listOf(7 to -0.4f, 0 to -0.9f),
            ),
        )
        assertEquals("doesn't", text)
    }

    @Test
    fun lmStateCarriesAcrossSegments() {
        // Corpus strongly prefers "▁pain" after "▁chest" (bigram 4 -> 5), whereas
        // at sentence start "▁pane" (6) is slightly preferred.
        val segTokenizer = MedAsrTokenizer(
            listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁chest", "▁pain", "▁pane"),
        )
        val segLm = languageModelOf(
            order = 2,
            vocabulary = 7,
            unknown = -6f,
            ngrams = mapOf(
                listOf(1, 4) to (-1f to 0f),
                listOf(1, 6) to (-1f to 0f),
                listOf(1, 5) to (-6f to 0f),
                listOf(4, 5) to (-0.05f to 0f),
                listOf(4, 6) to (-8f to 0f),
            ),
        )
        val segSearch = MedAsrBeamSearch(segTokenizer, segLm, lexicon = null)
        val first = segSearch.decodeWithState(
            framesOf(listOf(4 to -0.1f, 0 to -3.0f)),
            isFinalSegment = false,
        )
        assertEquals("chest", first.text)
        // Acoustic frames slightly favor "pane" over "pain", but carrying LM state
        // from "chest" tips the balance to "pain".
        val secondFrames = framesOf(listOf(6 to -0.5f, 5 to -0.9f))
        assertEquals("pane", segSearch.decode(secondFrames))
        val second = segSearch.decodeWithState(
            secondFrames,
            initialState = first.endState,
            isFinalSegment = true,
        )
        assertEquals("pain", second.text)
    }

    @Test
    fun alphanumericHotwordsAreParsedAndBoosted() {
        val parsed = MedAsrBeamSearch.parseHotwords("Check HbA1c, B12, and 120 mg/dL")
        assertEquals(setOf("check", "hba1c", "b12", "and", "mg", "dl"), parsed)

        val alphaTokenizer = MedAsrTokenizer(
            listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁b", "12", "20"),
        )
        val flatLm = languageModelOf(order = 2, vocabulary = 7, unknown = -3f, ngrams = emptyMap())
        val alphaSearch = MedAsrBeamSearch(alphaTokenizer, flatLm, lexicon)
        val frames = framesOf(
            listOf(4 to -0.1f, 0 to -3.0f),
            listOf(6 to -0.4f, 5 to -0.9f),
        )
        assertEquals("b20", alphaSearch.decode(frames))
        assertEquals("b12", alphaSearch.decode(frames, hotwords = setOf("b12")))
    }

    /** Builds the top-k tensors the exported graph produces, frame by frame. */
    private fun framesOf(vararg frames: List<Pair<Int, Float>>): MedAsrAlternatives {
        val perFrame = frames.first().size
        require(frames.all { it.size == perFrame }) { "Every frame needs the same k" }
        val ids = IntArray(frames.size * perFrame)
        val logProbs = FloatArray(ids.size)
        frames.forEachIndexed { frame, alternatives ->
            alternatives.forEachIndexed { rank, (id, logProb) ->
                ids[frame * perFrame + rank] = id
                logProbs[frame * perFrame + rank] = logProb
            }
        }
        return MedAsrAlternatives(ids, logProbs, frames.size, perFrame)
    }
}
