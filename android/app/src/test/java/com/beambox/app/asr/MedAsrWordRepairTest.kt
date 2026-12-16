package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class MedAsrWordRepairTest {

    // A miniature of the real vocabulary: specials first, then the pieces that
    // spell "belly" one way and "beely" the other.
    private val tokenizer = MedAsrTokenizer(
        listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁be", "l", "ly", "e", ".", "▁ap", "ix", "aban"),
    )
    private val lexicon = lexiconOf("be" to 20, "bell" to 10, "belly" to 0, "sat" to 30)
    private val repair = MedAsrWordRepair(tokenizer, lexicon)

    @Test
    fun rewritesANonWordWhenARealWordFitsTheAudioNearlyAsWell() {
        // The frame that emitted "e" ranked "l" a close second: "beely" is a
        // word nobody has written, "belly" is one letter and 0.5 nats away.
        val text = repair.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.7f, 5 to -1.2f),
                listOf(6 to -0.1f, 0 to -2.0f),
                listOf(0 to -0.1f, 8 to -3.0f),
            ),
        )
        assertEquals("belly", text)
    }

    @Test
    fun keepsTheDictatedSpellingWhenTheRealWordSoundsNothingLikeIt() {
        val text = repair.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.1f, 5 to -9.0f),
                listOf(6 to -0.1f, 0 to -2.0f),
                listOf(0 to -0.1f, 8 to -3.0f),
            ),
        )
        assertEquals("beely", text)
    }

    @Test
    fun leavesAWordTheLexiconKnowsExactlyAsDictated() {
        val text = repair.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(5 to -0.3f, 7 to -1.4f),
                listOf(6 to -0.1f, 0 to -2.0f),
            ),
        )
        assertEquals("belly", text)
    }

    @Test
    fun aNameTheLexiconCannotPlaceSurvivesUntouched() {
        // Nothing in the lexicon starts with "ap", so the search has no
        // candidate at all and the dictated drug name stands.
        val text = repair.decode(
            framesOf(
                listOf(9 to -0.1f, 4 to -3.0f),
                listOf(10 to -0.2f, 0 to -2.5f),
                listOf(11 to -0.1f, 0 to -2.0f),
            ),
        )
        assertEquals("apixaban", text)
    }

    @Test
    fun punctuationRidesAlongWithoutJoiningTheWord() {
        val text = repair.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.7f, 5 to -1.2f),
                listOf(6 to -0.1f, 0 to -2.0f),
                listOf(8 to -0.2f, 0 to -1.0f),
            ),
        )
        assertEquals("belly.", text)
    }

    @Test
    fun repairsOneWordWithoutDisturbingItsNeighbours() {
        val text = repair.decode(
            framesOf(
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(5 to -0.3f, 7 to -1.4f),
                listOf(6 to -0.1f, 0 to -2.0f),
                listOf(4 to -0.1f, 9 to -3.0f),
                listOf(0 to -0.2f, 5 to -2.0f),
                listOf(7 to -0.7f, 5 to -1.2f),
                listOf(6 to -0.1f, 0 to -2.0f),
            ),
        )
        assertEquals("belly belly", text)
    }

    @Test
    fun heldSoundFromPreviousWordDoesNotBlockRepair() {
        val frames = mutableListOf(
            listOf(4 to -0.1f, 9 to -9f),
            listOf(5 to -0.1f, 7 to -9f),
        )
        repeat(12) { frames += listOf(6 to -0.1f, 0 to -9f) }
        frames += listOf(4 to -0.1f, 9 to -9f)
        frames += listOf(7 to -0.7f, 5 to -1.2f)
        frames += listOf(6 to -0.1f, 0 to -9f)
        assertEquals("belly belly", repair.decode(framesOf(*frames.toTypedArray())))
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
