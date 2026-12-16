package com.beambox.app.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechActivityDetectorTest {
    @Test fun sustainedSpeechNeverRaisesTheNoiseFloorOverTheSpeaker() {
        val detector = SpeechActivityDetector()
        repeat(10000) { assertTrue(detector.isSpeech(0.02f)) }
        repeat(100) { assertTrue(detector.isSpeech(0.004f)) }
        assertFalse(detector.isSpeech(0f))
    }

    @Test fun backgroundNoiseDoesNotCountAsSpeech() {
        val detector = SpeechActivityDetector()
        repeat(10000) { assertFalse(detector.isSpeech(0.002f)) }
        assertTrue(detector.isSpeech(0.01f))
    }
}
