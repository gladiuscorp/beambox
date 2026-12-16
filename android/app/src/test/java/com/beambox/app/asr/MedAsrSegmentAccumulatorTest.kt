package com.beambox.app.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MedAsrSegmentAccumulatorTest {
    @Test
    fun commitsSegmentsAndKeepsOnlyUnprocessedTail() {
        val accumulator = MedAsrSegmentAccumulator()
        accumulator.commit(3, " acute pulmonary embolism ", nextLmState = 42L, nextSpeechLevel = 0.12)
        accumulator.commit(5, "", nextLmState = 99L, nextSpeechLevel = 0.001)

        assertEquals(42L, accumulator.lmState)
        assertEquals(0.12, accumulator.speechLevel, 1e-9)
        assertArrayEquals(floatArrayOf(5f, 6f), accumulator.remaining(FloatArray(7) { it.toFloat() }), 0f)
        assertEquals(
            "acute pulmonary embolism start apixaban",
            accumulator.merge(" start apixaban "),
        )
    }
}
