package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class MedAsrFeatureExtractorTest {
    @Test
    fun matchesTransformersLasrFrontend() {
        val pcm = FloatArray(1_000) { index ->
            (0.2 * sin(2.0 * PI * 440.0 * index / 16_000.0) +
                0.05 * cos(2.0 * PI * 1_200.0 * index / 16_000.0)).toFloat()
        }

        val features = MedAsrFeatureExtractor.extract(pcm)

        assertEquals(4, features.frameCount)
        assertEquals(4 * 128, features.values.size)
        assertEquals(-11.512925f, features.values[0], 1e-4f)
        assertEquals(-10.649404f, features.values[1], 1e-4f)
        assertEquals(2.413851f, features.values[20], 1e-4f)
        assertEquals(-6.490090f, features.values[50], 1e-4f)
        assertEquals(2.414049f, features.values[128 + 20], 1e-4f)
        assertEquals(-6.461408f, features.values[3 * 128 + 50], 1e-4f)
    }
}
