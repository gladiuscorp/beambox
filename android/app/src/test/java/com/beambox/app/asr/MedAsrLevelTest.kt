package com.beambox.app.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class MedAsrLevelTest {

    private fun tone(seconds: Float, amplitude: Float) =
        FloatArray((seconds * 16_000).toInt()) { (amplitude * sin(2 * PI * 220 * it / 16_000)).toFloat() }

    private fun rms(pcm: FloatArray, from: Int = 0, to: Int = pcm.size): Double =
        sqrt((from until to).sumOf { pcm[it].toDouble() * pcm[it] } / (to - from))

    @Test
    fun quietSpeechIsBroughtUpToTheLevelMedAsrExpects() {
        assertEquals(0.3, rms(MedAsrLevel.normalize(tone(2f, 0.02f))), 0.01)
    }

    @Test
    fun loudSpeechIsBroughtDown() {
        assertEquals(0.3, rms(MedAsrLevel.normalize(tone(2f, 0.9f))), 0.01)
    }

    @Test
    fun pausesDoNotCountAgainstTheSpeechAroundThem() {
        // One second of speech in ten: the level is judged on the speech.
        val pcm = tone(1f, 0.02f) + FloatArray(9 * 16_000)
        val out = MedAsrLevel.normalize(pcm)
        assertEquals(0.3, rms(out, 0, 16_000), 0.01)
    }

    @Test
    fun silenceGetsNoMoreThanTheMaximumGain() {
        val hiss = FloatArray(16_000) { if (it % 2 == 0) 1e-4f else -1e-4f }
        assertEquals(30 * 1e-4, rms(MedAsrLevel.normalize(hiss)), 1e-5)
        assertArrayEquals(FloatArray(16_000), MedAsrLevel.normalize(FloatArray(16_000)), 0f)
    }

    @Test
    fun audioShorterThanOneWindowIsLeftAlone() {
        val short = FloatArray(399) { 0.01f }
        assertArrayEquals(short, MedAsrLevel.normalize(short), 0f)
    }

    @Test
    fun impulsiveDeskBumpDoesNotCrushSpeechGainAndStaysClamped() {
        val pcm = tone(2f, 0.02f)
        // One 25 ms full-scale click/bump inside quiet speech.
        for (i in 0 until 400) pcm[i] = 0.95f
        val out = MedAsrLevel.normalize(pcm)
        assertEquals(0.3, rms(out, 400, out.size), 0.02)
        for (sample in out) {
            assertEquals(true, sample in -1f..1f)
        }
    }

    @Test
    fun lowFrequencyRumbleAndDcOffsetDoNotCrushSpeechGain() {
        val speech = tone(2f, 0.02f)
        // Add strong 15 Hz handling rumble + DC offset below MedASR's 125 Hz mel floor.
        val pcm = FloatArray(speech.size) { i ->
            (speech[i] + 0.25 + 0.15 * sin(2 * PI * 15 * i / 16_000)).toFloat()
        }
        val out = MedAsrLevel.normalize(pcm)
        // Skip the first 100 ms filter settling transient; after that, DC & 15 Hz rumble
        // are filtered out and the 220 Hz speech sits cleanly at 0.3 RMS without clipping.
        val steadyMean = (1_600 until out.size).sumOf { out[it].toDouble() } / (out.size - 1_600)
        assertEquals(0.0, steadyMean, 0.01)
        assertEquals(0.3, rms(out, 1_600, out.size), 0.02)
    }

    @Test
    fun referenceLevelPreventsQuietTailFromBoostingRoomNoise() {
        val speech = MedAsrLevel.normalizeWithLevel(tone(2f, 0.1f))
        val quietHiss = FloatArray(16_000) { if (it % 2 == 0) 0.001f else -0.001f }
        val withoutRef = MedAsrLevel.normalizeWithLevel(quietHiss)
        val withRef = MedAsrLevel.normalizeWithLevel(quietHiss, referenceLevel = speech.speechLevel)
        // Without reference, hiss gets boosted 30x; with reference, gain is held near speech gain.
        assertEquals(true, rms(withRef.pcm) < rms(withoutRef.pcm) / 2.0)
    }
}
