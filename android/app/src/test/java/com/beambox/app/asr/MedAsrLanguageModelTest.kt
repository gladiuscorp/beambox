package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class MedAsrLanguageModelTest {

    // Pieces 0..3 are the specials; 4, 5 and 6 stand in for real pieces.
    private val model = languageModelOf(
        order = 3,
        vocabulary = 8,
        unknown = -9f,
        ngrams = mapOf(
            listOf(1) to (0f to -0.5f),
            listOf(2) to (-3f to 0f),
            listOf(3) to (-9f to 0f),
            listOf(4) to (-2f to -0.25f),
            listOf(5) to (-2.5f to -0.75f),
            listOf(6) to (-4f to 0f),
            listOf(1, 4) to (-0.5f to -1f),
            listOf(4, 5) to (-0.25f to -0.125f),
            listOf(1, 4, 5) to (-0.0625f to 0f),
        ),
    )

    private fun state(vararg pieces: Int) = pieces.fold(0L) { state, piece -> model.next(state, piece) }

    @Test
    fun anNGramTheModelHoldsScoresExactly() {
        assertEquals(-0.0625, model.score(state(1, 4), 5), 1e-9)
        assertEquals(-0.25, model.score(state(4), 5), 1e-9)
        assertEquals(-2.0, model.score(0L, 4), 1e-9)
    }

    @Test
    fun aMissingNGramBacksOffThroughEachContextItHas() {
        // P(6 | 1 4): no trigram, no bigram (4 6); pays the backoffs of
        // (1 4) and (4), then the unigram.
        assertEquals(-1.0 - 0.25 - 4.0, model.score(state(1, 4), 6), 1e-9)
        // P(5 | 6 4): the context (6 4) is unknown, which backs off for free.
        assertEquals(-0.25, model.score(state(6, 4), 5), 1e-9)
    }

    @Test
    fun piecesTheModelNeverSawScoreAsUnknown() {
        assertEquals(-9.0, model.score(0L, 7), 1e-9)
        assertEquals(-0.75 - 9.0, model.score(state(5), 7), 1e-9)
    }

    @Test
    fun theStateKeepsOnlyWhatTheLongestNGramCanUse() {
        assertEquals(state(4, 5), state(6, 1, 4, 5))
        assertEquals(model.next(0L, MedAsrTokenizer.SENTENCE_START), model.start)
    }

    @Test
    fun rejectsSomethingThatIsNotAModel() {
        assertThrows(IllegalStateException::class.java) {
            MedAsrLanguageModel.read(ByteArrayInputStream("MLEX1 not this".toByteArray()))
        }
    }
}
