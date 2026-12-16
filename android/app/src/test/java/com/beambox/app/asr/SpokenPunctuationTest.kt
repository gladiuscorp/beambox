package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenPunctuationTest {
    @Test
    fun convertsMedAsrMarkersAndRemovesEndToken() {
        val raw = "[FINDINGS] {colon} No embolus {period} {new paragraph} [IMPRESSION] {colon} Normal {period}</s>"

        assertEquals(
            "[FINDINGS]: No embolus.\n\n[IMPRESSION]: Normal.",
            SpokenPunctuation.convert(raw),
        )
    }

    @Test
    fun squareBracketedMarkersConvertLikeBracedOnes() {
        assertEquals("No embolus.", SpokenPunctuation.convert("No embolus [period]"))
    }

    @Test
    fun convertsPlainSpokenCommands() {
        assertEquals(
            "Take five milligrams, twice daily. Any allergies?",
            SpokenPunctuation.convert(
                "Take five milligrams comma twice daily period Any allergies question mark",
            ),
        )
    }

    @Test
    fun literalPrefixPreservesACommandWord() {
        assertEquals(
            "Her menstrual literal period was irregular.",
            SpokenPunctuation.convert("Her menstrual literal literal period was irregular period"),
        )
        assertEquals(
            "Her menstrual period was irregular.",
            SpokenPunctuation.convert("Her menstrual literal period was irregular period"),
        )
    }

    @Test
    fun doesNotDoubleUpWhenWhisperAlsoGuessedThePunctuation() {
        // Whisper writes the command word *and* its own sentence stop.
        assertEquals(
            "The patient is stable.",
            SpokenPunctuation.convert("The patient is stable. Period."),
        )
        assertEquals(
            "Take it twice daily, with food.",
            SpokenPunctuation.convert("Take it twice daily, comma with food period."),
        )
        assertEquals(
            "Any allergies?",
            SpokenPunctuation.convert("Any allergies question mark?"),
        )
    }

    @Test
    fun breakCommandsKeepTheStopThatEndedThePreviousSentence() {
        assertEquals(
            "That is done.\nNext item.",
            SpokenPunctuation.convert("That is done. Next paragraph. Next item period"),
        )
        assertEquals(
            "First line.\nSecond line.",
            SpokenPunctuation.convert("First line period new line Second line period"),
        )
    }

    @Test
    fun paragraphAliasesAllBreak() {
        for (phrase in listOf("new paragraph", "paragraph break")) {
            assertEquals(phrase, "a\n\nb", SpokenPunctuation.convert("a $phrase b"))
        }
        for (phrase in listOf("next paragraph", "new line", "next line", "newline", "line break")) {
            assertEquals(phrase, "a\nb", SpokenPunctuation.convert("a $phrase b"))
        }
    }

    @Test
    fun nextParagraphPreservesOneEnterAtRecordingBoundaries() {
        for (command in listOf("next paragraph", "Next paragraph.", "NEXT\tPARAGRAPH", "{next paragraph}", "[next paragraph]")) {
            assertEquals(command, "\n", SpokenPunctuation.convert(command))
            assertEquals(command, "Done.\n", SpokenPunctuation.convert("Done. $command"))
            assertEquals(command, "\nNext item.", SpokenPunctuation.convert("$command Next item."))
        }
        assertEquals("next paragraph", SpokenPunctuation.convert("literal next paragraph"))
    }

    @Test
    fun convertsKnownMalformedMedAsrParagraphMarkers() {
        for (marker in listOf("{next} para}graph}", "{next para}graph}", "{NEXT}\tPARA}GRAPH}")) {
            assertEquals(marker, "\n", SpokenPunctuation.convert(marker))
            assertEquals(marker, "Done.\n", SpokenPunctuation.convert("Done. $marker"))
            assertEquals(marker, "\nNext item.", SpokenPunctuation.convert("$marker Next item."))
            assertEquals(marker, "Done.\nNext item.", SpokenPunctuation.convert("Done. $marker Next item."))
        }
        assertEquals(
            "No AFib on telemetry as per medicine.\nWe will discontinue his Foley catheter today.",
            SpokenPunctuation.convert(
                "No AFib on telemetry as per medicine. {next} para}graph} " +
                    "We will discontinue his Foley catheter today.",
            ),
        )
    }

    @Test
    fun malformedMarkerNormalizationPreservesUnrelatedBracesAndHeaders() {
        val text = "[FINDINGS] {patient} {next} appointment {paragraph} para}graph}"
        assertEquals(text, SpokenPunctuation.convert(text))
        val embedded = "prefix{next} para}graph} {next para}graph}suffix"
        assertEquals(embedded, SpokenPunctuation.convert(embedded))
    }

    @Test
    fun preservesCommonClinicalColonAndPeriodPhrases() {
        assertEquals(
            "Mass in the ascending colon with colon cancer history.",
            SpokenPunctuation.convert("Mass in the ascending colon with colon cancer history period"),
        )
        assertEquals(
            "Last menstrual period was two weeks ago. Recovery period was normal.",
            SpokenPunctuation.convert(
                "Last menstrual period was two weeks ago period Recovery period was normal period",
            ),
        )
    }
}
