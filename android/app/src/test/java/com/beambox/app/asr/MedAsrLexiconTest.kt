package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MedAsrLexiconTest {

    private val lexicon = lexiconOf("be" to 20, "bell" to 10, "belly" to 0, "saturated" to 5)

    @Test
    fun findsWholeWordsAndRejectsNonWords() {
        assertTrue(lexicon.contains(bytes("belly"), 5))
        assertTrue(lexicon.contains(bytes("saturated"), 9))
        assertFalse(lexicon.contains(bytes("beely"), 5))
        assertFalse(lexicon.contains(bytes("cturated"), 8))
    }

    @Test
    fun narrowsByPrefixAndKnowsWhenAPrefixIsItselfAWord() {
        val be = checkNotNull(lexicon.startingWith(lexicon.everything(), bytes("be"), 2))
        assertEquals(3, be.count())
        assertTrue(lexicon.holdsWord(be, 2))

        val bel = checkNotNull(lexicon.startingWith(be, bytes("bel"), 3))
        assertEquals(2, bel.count())
        assertFalse(lexicon.holdsWord(bel, 3))
        assertEquals(10, lexicon.rank(checkNotNull(lexicon.startingWith(bel, bytes("bell"), 4))))
    }

    @Test
    fun aPrefixNoWordHasNarrowsToNothing() {
        assertNull(lexicon.startingWith(lexicon.everything(), bytes("bex"), 3))
        // Narrowing only ever searches inside the range it was given.
        val saturated = checkNotNull(lexicon.startingWith(lexicon.everything(), bytes("sat"), 3))
        assertNull(lexicon.startingWith(saturated, bytes("bell"), 4))
    }

    private fun bytes(word: String) = word.toByteArray(Charsets.UTF_8)
}
