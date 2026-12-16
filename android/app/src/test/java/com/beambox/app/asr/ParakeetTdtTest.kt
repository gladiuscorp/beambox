package com.beambox.app.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ParakeetTdtTest {

    private val vocab = ParakeetVocab.parse(
        listOf("<unk> 0", "▁the 1", "▁pat 2", "ient 3", ". 4", "<blk> 5"),
    )

    @Test
    fun vocabJoinsPiecesAtWordStarts() {
        assertEquals(5, vocab.blank)
        assertEquals("the patient.", vocab.decode(intArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun vocabDropsUnknownAndBlank() {
        assertEquals("the patient", vocab.decode(intArrayOf(0, 1, 5, 2, 3)))
    }

    /** Scores where [token] and duration index [skip] win. */
    private fun scores(token: Int, skip: Int) = FloatArray(6 + 5).also {
        it[token] = 1f
        it[6 + skip] = 1f
    }

    @Test
    fun durationsSkipFramesAndStateAdvancesOnlyOnPieces() {
        val visited = ArrayList<Pair<Int, Int>>()
        var accepted = 0
        // frame 0: "the", stay (dur 0); frame 0 again: blank, skip 2;
        // frame 2: "pat", skip 1; frame 3: "ient", skip 4 → past the end.
        val script = ArrayDeque(listOf(scores(1, 0), scores(5, 2), scores(2, 1), scores(3, 4)))
        val ids = ParakeetTdtSearch(blank = 5, vocabSize = 6).decode(
            frames = 6,
            step = { frame, previous -> visited += frame to previous; script.removeFirst() },
            accept = { accepted++ },
        )
        assertArrayEquals(intArrayOf(1, 2, 3), ids)
        assertEquals(listOf(0 to 5, 0 to 1, 2 to 1, 3 to 2), visited)
        assertEquals(3, accepted)
    }

    @Test
    fun blankWithZeroDurationStillAdvances() {
        var calls = 0
        val ids = ParakeetTdtSearch(blank = 5, vocabSize = 6).decode(
            frames = 3,
            step = { _, _ -> calls++; scores(5, 0) },
            accept = {},
        )
        assertEquals(0, ids.size)
        assertEquals(3, calls)
    }

    @Test
    fun repeatedPiecesAreCappedPerFrame() {
        val ids = ParakeetTdtSearch(blank = 5, vocabSize = 6, maxSymbolsPerFrame = 3).decode(
            frames = 1,
            step = { _, _ -> scores(1, 0) },
            accept = {},
        )
        assertEquals(3, ids.size)
    }
}
