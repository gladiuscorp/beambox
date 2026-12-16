package com.beambox.app.asr

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Regression test against Android's ICU regex engine, not the desktop JDK. */
@RunWith(AndroidJUnit4::class)
class SpokenPunctuationAndroidTest {
    @Test
    fun convertsMalformedMedAsrParagraphMarkersOnAndroid() {
        for (marker in listOf("{next} para}graph}", "{next para}graph}", "{NEXT}\tPARA}GRAPH}")) {
            assertEquals("\n", SpokenPunctuation.convert(marker))
            assertEquals("Done.\nNext item.", SpokenPunctuation.convert("Done. $marker Next item."))
        }
    }

    @Test
    fun convertsMedAsrMarkersOnAndroid() {
        assertEquals(
            "[FINDINGS]: Acute PE.\n\n[IMPRESSION]: Start apixaban.",
            SpokenPunctuation.convert(
                "[FINDINGS] {colon} Acute PE {period} {new paragraph} " +
                    "[IMPRESSION] {colon} Start apixaban {period}</s>",
            ),
        )
    }
}
