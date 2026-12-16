package com.beambox.app.ui

import com.beambox.app.asr.WhisperModel
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTest {
    @Test fun recordingDefaultsToManualStop() {
        assertEquals(0, Settings().silenceStopSeconds)
    }


    @Test
    fun changingAwayFromEnglishReplacesEnglishOnlyModels() {
        val changed = Settings(
            model = WhisperModel.SMALL_EN,
            liveModel = WhisperModel.BASE_EN,
        ).withLanguage("fr")

        assertEquals("fr", changed.language)
        assertEquals(WhisperModel.SMALL, changed.model)
        assertEquals(WhisperModel.BASE, changed.liveModel)
    }

    @Test
    fun changingLanguageKeepsCompatibleMultilingualModels() {
        val changed = Settings(
            model = WhisperModel.LARGE_V3_TURBO,
            liveModel = WhisperModel.SMALL,
        ).withLanguage("de")

        assertEquals(WhisperModel.LARGE_V3_TURBO, changed.model)
        assertEquals(WhisperModel.SMALL, changed.liveModel)
    }
}
