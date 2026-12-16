package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperModelTest {

    @Test
    fun catalogUsesUniqueIdsFilesAndValidChecksums() {
        assertEquals(WhisperModel.entries.size, WhisperModel.entries.map { it.id }.toSet().size)
        val allFiles = WhisperModel.entries.flatMap { it.files }
        assertEquals(allFiles.size, allFiles.map { it.fileName }.toSet().size)
        WhisperModel.entries.forEach { model ->
            assertTrue(model.approxBytes > 1_000_000)
            model.files.forEach { assertTrue(it.sha256.matches(Regex("[0-9a-f]{64}"))) }
        }
        assertTrue(WhisperModel.PARAKEET_TDT_V2.supportsFinal)
        assertFalse(WhisperModel.PARAKEET_TDT_V2.supportsLanguage("fr"))
        assertEquals(661_331_448L, WhisperModel.PARAKEET_TDT_V2.totalBytes)
    }

    @Test
    fun englishWeightsRejectOtherLanguagesAndAutoDetection() {
        assertTrue(WhisperModel.SMALL_EN.supportsLanguage("en"))
        assertFalse(WhisperModel.SMALL_EN.supportsLanguage("fr"))
        assertFalse(WhisperModel.SMALL_EN.supportsLanguage("auto"))
        assertTrue(WhisperModel.SMALL.supportsLanguage("fr"))
        assertTrue(WhisperModel.SMALL.supportsLanguage("auto"))
        assertTrue(WhisperModel.MEDASR.supportsLanguage("en"))
        assertFalse(WhisperModel.MEDASR.supportsLanguage("fr"))
        assertFalse(WhisperModel.MEDASR.supportsLive)
        assertTrue(WhisperModel.MEDASR.supportsFinal)
    }
}
