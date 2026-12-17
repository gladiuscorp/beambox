package com.beambox.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.beambox.app.asr.SpokenPunctuation

class SendPlanTest {

    @Test
    fun `the first press types everything`() {
        val plan = SendPlan.of("patient is stable", typedChars = 0)
        assertEquals("patient is stable", plan.text)
        assertFalse(plan.resending)
    }

    @Test
    fun `dictating more and sending types only the addition`() {
        val plan = SendPlan.of("patient is stable. discharge home", typedChars = 18)
        // The separating space belongs to the new part, so it is typed too.
        assertEquals(" discharge home", plan.text)
        assertFalse(plan.resending)
    }

    @Test
    fun `a second press with nothing new types the whole text again`() {
        // This was the bug: it used to come out empty, and send quietly did nothing.
        val plan = SendPlan.of("patient is stable", typedChars = "patient is stable".length)
        assertEquals("patient is stable", plan.text)
        assertTrue(plan.resending)
    }

    @Test
    fun `a trailing space alone counts as nothing new`() {
        val plan = SendPlan.of("patient is stable ", typedChars = 17)
        assertEquals("patient is stable ", plan.text)
        assertTrue(plan.resending)
    }

    @Test
    fun `next paragraph alone sends one Enter`() {
        val transcript = TranscriptText.append("", SpokenPunctuation.convert("Next paragraph."))
        val plan = SendPlan.of(transcript, typedChars = 0)
        assertEquals("\n", plan.text)
        assertTrue(TranscriptText.hasContent(plan.text))
        assertFalse(plan.resending)
    }

    @Test
    fun `next paragraph after sent text sends only Enter`() {
        val existing = "Done."
        val transcript = TranscriptText.append(existing, SpokenPunctuation.convert("next paragraph"))
        val plan = SendPlan.of(transcript, typedChars = existing.length)
        assertEquals("Done.\n", transcript)
        assertEquals("\n", plan.text)
        assertFalse(plan.resending)
        assertEquals("Done.\nNext item.", TranscriptText.append(transcript, "Next item."))
    }

    @Test
    fun `malformed MedASR paragraph after sent text sends only Enter`() {
        val existing = "Done."
        for (marker in listOf("{next} para}graph}", "{next para}graph}")) {
            val transcript = TranscriptText.append(existing, SpokenPunctuation.convert(marker))
            val plan = SendPlan.of(transcript, typedChars = existing.length)
            assertEquals("Done.\n", transcript)
            assertEquals("\n", plan.text)
            assertFalse(plan.resending)
        }
    }

    @Test
    fun `Enter before new text survives the next recording`() {
        assertEquals("\nNext item.", TranscriptText.append("\n", "Next item."))
        assertEquals("Done.\nNext item.", TranscriptText.append("Done.", "\nNext item."))
        assertEquals("Done.", TranscriptText.append("Done.", ""))
    }

    @Test
    fun `an empty box has nothing to send`() {
        assertTrue(SendPlan.of("", typedChars = 0).text.isBlank())
    }

    @Test
    fun `a stale count longer than the text is tolerated`() {
        // Hand-editing can shorten the box below what was typed.
        val plan = SendPlan.of("short", typedChars = 50)
        assertEquals("short", plan.text)
        assertTrue(plan.resending)
    }

    @Test
    fun `a draft keeps only what was never sent`() {
        // Send A, dictate B: a restart must offer B alone, not A+B as unsent.
        val transcript = "Patient seen today. Plan discharge."
        val sentA = "Patient seen today.".length
        assertEquals(" Plan discharge.", unsentPart(transcript, sentA))
        assertEquals("", unsentPart(transcript, transcript.length))
        assertEquals(transcript, unsentPart(transcript, 0))
        // A legacy draft with a stale offset past the end is treated as fully sent.
        assertEquals("", unsentPart("short", 50))
    }

    @Test
    fun `short text is one piece`() {
        assertEquals(listOf("hello world"), splitForBridge("hello world", 8192))
    }

    @Test
    fun `long text splits at spaces within the byte limit and rejoins exactly`() {
        val text = (1..3000).joinToString(" ") { "word$it" } + " é中🙂"
        val pieces = splitForBridge(text, 8192)
        assertTrue(pieces.size > 1)
        assertEquals(text, pieces.joinToString(""))
        pieces.forEach { assertTrue(it.toByteArray(Charsets.UTF_8).size <= 8192) }
        pieces.dropLast(1).forEach { assertTrue(it.last().isWhitespace()) }
    }

    @Test
    fun `a run without spaces splits on code points`() {
        val text = "🙂".repeat(10)
        val pieces = splitForBridge(text, 9)
        assertEquals(text, pieces.joinToString(""))
        pieces.forEach { assertTrue(it.toByteArray(Charsets.UTF_8).size <= 9) }
    }
}
