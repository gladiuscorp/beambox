package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MedAsrTokenizerTest {
    @Test
    fun collapsesCtcRepeatsBlanksAndSpecialTokens() {
        val tokenizer = MedAsrTokenizer(
            listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁hello", "▁world", "."),
        )

        assertEquals(
            "hello hello world.",
            tokenizer.decode(intArrayOf(4, 4, 0, 4, 5, 5, 6, 2)),
        )
    }

    @Test
    fun anUnknownPieceIsDroppedRatherThanTypedAsAReplacementCharacter() {
        val tokenizer = MedAsrTokenizer(
            listOf("<epsilon>", "<s>", "</s>", "<unk>", "▁hello", "▁world"),
        )

        assertEquals("hello world", tokenizer.decode(intArrayOf(4, 3, 0, 5)))
    }

    @Test
    fun transcribersNotesAreDroppedButTheWordItselfIsKept() {
        assertEquals("The patient is stable.", MedAsrTokenizer.withoutNotes("The patient [unintelligible] is stable."))
        assertEquals("Normal.", MedAsrTokenizer.withoutNotes("[Unintelligible] Normal."))
        assertEquals("Stable.", MedAsrTokenizer.withoutNotes("Stable {inaudible}."))
        assertEquals("Stable.", MedAsrTokenizer.withoutNotes("Stable [un]."))
        assertEquals("[FINDINGS]: Normal.", MedAsrTokenizer.withoutNotes("[FINDINGS]: Normal."))
        assertEquals("Speech was unintelligible.", MedAsrTokenizer.withoutNotes("Speech was unintelligible."))
    }

    @Test
    fun onlyWhatSomeoneSaidCountsAsSpeech() {
        assertFalse(MedAsrTokenizer.speaks("[unintelligible]"))
        assertFalse(MedAsrTokenizer.speaks("[singing] ."))
        assertTrue(MedAsrTokenizer.speaks("[FINDINGS]"))
        assertTrue(MedAsrTokenizer.speaks("{period}"))
        assertTrue(MedAsrTokenizer.speaks("62"))
    }
}
