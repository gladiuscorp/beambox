package com.beambox.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SileroVadTest {
    @Test
    fun returnsNullWhenNoFrameReachesThreshold() {
        val probs = floatArrayOf(0.05f, 0.12f, 0.34f, 0.10f)
        assertNull(SileroVad.speechRange(probs, 0.35f, 512, 2_560, 4 * 512))
    }

    @Test
    fun trimsLeadingAndTrailingSilenceWithMargin() {
        // 20 frames (10,240 samples); speech only on frames 10..12.
        val probs = FloatArray(20) { if (it in 10..12) 0.8f else 0.05f }
        val range = SileroVad.speechRange(
            probs = probs,
            threshold = 0.35f,
            frameSamples = 512,
            marginSamples = 1_024,
            totalSamples = 20 * 512,
        )
        assertEquals((10 * 512 - 1_024)..(13 * 512 + 1_024), range)
    }

    @Test
    fun clampsMarginToAudioBounds() {
        val probs = floatArrayOf(0.9f, 0.1f, 0.8f)
        val range = SileroVad.speechRange(
            probs = probs,
            threshold = 0.35f,
            frameSamples = 512,
            marginSamples = 2_560,
            totalSamples = 3 * 512,
        )
        assertEquals(0..(3 * 512), range)
    }
}
