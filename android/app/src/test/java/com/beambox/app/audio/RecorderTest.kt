package com.beambox.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecorderTest {
    @Test
    fun splitsHalfwayThroughThePause() {
        // Speech ended at 1.0 s; 1.0 s of silence since. Split at 1.5 s, leaving
        // half a second for a quiet word onset that speech detection missed.
        assertEquals(24_000, Recorder.pauseSplit(0, 16_000, 32_000, 14_400))
    }

    @Test
    fun waitsUntilThePauseIsLongEnough() {
        assertNull(Recorder.pauseSplit(0, 16_000, 30_000, 14_400))
    }

    @Test
    fun neverSplitsBeforeAnySpeech() {
        assertNull(Recorder.pauseSplit(0, 0, 32_000, 14_400))
    }

    @Test
    fun neverSplitsAtOrBeforeTheLastSplit() {
        assertNull(Recorder.pauseSplit(24_000, 16_000, 32_000, 14_400))
    }
}
