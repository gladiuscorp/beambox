package com.beambox.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionsTest {

    @Test
    fun `fixing one word learns it next to its neighbour`() {
        val learned = Corrections.learn(
            "Apply a back dressing to the wound.",
            "Apply a VAC dressing to the wound.",
        ).single()
        assertEquals(Correction("back", "VAC", after = "dressing"), learned)
        assertEquals("back dressing → VAC dressing", learned.label)
    }

    @Test
    fun `a word at the end of a sentence is tied to the word before it`() {
        val learned = Corrections.learn("Change the wound back. Then dress.", "Change the wound VAC. Then dress.")
        assertEquals(Correction("back", "VAC", before = "wound"), learned.single())
    }

    @Test
    fun `a common word is a weaker neighbour than a specific one`() {
        val learned = Corrections.learn("the wound back in place", "the wound VAC in place")
        assertEquals(Correction("back", "VAC", before = "wound"), learned.single())
    }

    @Test
    fun `a fix tied to a neighbour leaves the real word alone`() {
        val rules = listOf(Correction("back", "VAC", after = "dressing"))
        assertEquals(
            "Lower back pain. VAC dressing changed.",
            Corrections.apply("Lower back pain. back dressing changed.", rules),
        )
    }

    @Test
    fun `a broad fix applies everywhere and keeps punctuation`() {
        val rules = listOf(Correction("back", "VAC"))
        assertEquals("VAC, then VAC.", Corrections.apply("back, then back.", rules))
    }

    @Test
    fun `a sentence-initial capital is kept and the user's capitals are not lowered`() {
        assertEquals(
            "Metoprolol daily. Start metoprolol.",
            Corrections.apply("Metal pro lol daily. Start metal pro lol.", listOf(Correction("metal pro lol", "metoprolol"))),
        )
        assertEquals("VAC dressing", Corrections.apply("back dressing", listOf(Correction("back", "VAC"))))
    }

    @Test
    fun `parts of other words are not touched`() {
        val rules = listOf(Correction("back", "VAC"))
        assertEquals("backup back-up feedback", Corrections.apply("backup back-up feedback", rules))
    }

    @Test
    fun `a phrase is never matched across a dictated new line`() {
        val rules = listOf(Correction("back", "VAC", after = "dressing"))
        assertEquals("back\ndressing", Corrections.apply("back\ndressing", rules))
    }

    @Test
    fun `several misheard words become one`() {
        val learned = Corrections.learn("start metal pro lol today", "start metoprolol today").single()
        assertEquals(Correction("metal pro lol", "metoprolol"), learned)
    }

    @Test
    fun `additions, deletions, case changes and numbers are not offered`() {
        assertTrue(Corrections.learn("patient is stable", "patient is stable and alert").isEmpty())
        assertTrue(Corrections.learn("patient is very stable", "patient is stable").isEmpty())
        assertTrue(Corrections.learn("patient is stable", "Patient is stable.").isEmpty())
        assertTrue(Corrections.learn("give 15 mg", "give 50 mg").isEmpty())
    }

    @Test
    fun `an edit that changes the meaning is never learned`() {
        assertTrue(Corrections.learn("pain in the left knee", "pain in the right knee").isEmpty())
        assertTrue(Corrections.learn("patient denies fever", "patient reports fever").isEmpty())
        assertTrue(Corrections.learn("she is stable", "he is stable").isEmpty())
    }

    @Test
    fun `a rewrite is not offered as a fix`() {
        assertTrue(
            Corrections.learn(
                "the patient reports mild pain overnight",
                "she slept badly because her knee ached all night",
            ).isEmpty(),
        )
    }

    @Test
    fun `separate fixes in one edit are each offered`() {
        val learned = Corrections.learn(
            "back dressing on the left, then a cat scan",
            "VAC dressing on the left, then a CT scan",
        )
        assertEquals(
            listOf(Correction("back", "VAC", after = "dressing"), Correction("cat", "CT", after = "scan")),
            learned,
        )
    }

    @Test
    fun `rules survive storage`() {
        val rules = listOf(Correction("back", "VAC", after = "dressing"), Correction("metal pro lol", "metoprolol"))
        assertEquals(rules, Corrections.decode(Corrections.encode(rules)))
        assertTrue(Corrections.decode("").isEmpty())
    }

    @Test
    fun `adding a rule for the same place replaces the old one`() {
        val rules = Corrections.add(listOf(Correction("back", "vac", after = "dressing")), Correction("back", "VAC", after = "dressing"))
        assertEquals(listOf(Correction("back", "VAC", after = "dressing")), rules)
    }

    @Test
    fun `typed rules are normalised and empty ones refused`() {
        assertEquals(Correction("back dressing", "VAC dressing"), Corrections.create("  Back   dressing ", "VAC dressing."))
        assertNull(Corrections.create("", "VAC"))
        assertNull(Corrections.create("vac", "vac"))
    }
}
