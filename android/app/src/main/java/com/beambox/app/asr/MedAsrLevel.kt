package com.beambox.app.asr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Brings dictation to the loudness MedASR transcribes best.
 *
 * MedASR's log-mel frontend does no normalization of its own, and the
 * VOICE_RECOGNITION microphone source deliberately skips automatic gain, so a
 * phone held at arm's length hands it speech far quieter than it was trained
 * on. On synthetic dictation in background noise, audio peaking at a tenth of
 * full scale came out with 28% of words wrong; scaled so its loudest tenth sits
 * at one fixed level, the same audio came out at 21%. Clean speech barely
 * moves either way. Silence and noise on their own still transcribe to
 * nothing at the largest gain allowed.
 */
internal object MedAsrLevel {
    /** RMS the loudest tenth of the audio is scaled to. */
    private const val TARGET = 0.3
    /** Enough for a whisper at arm's length, not enough to make hiss into speech. */
    private const val MAX_GAIN = 30.0
    /** 25 ms, the frontend's own analysis window. */
    private const val FRAME = 400

    // Second-order 60 Hz Butterworth high-pass filter at 16 kHz for energy measurement:
    // flat (<0.3% droop) across speech fundamentals while rejecting DC offset and
    // low-frequency handling rumble below MedASR's 125 Hz mel floor.
    private val hpfB0: Double
    private val hpfB1: Double
    private val hpfB2: Double
    private val hpfA1: Double
    private val hpfA2: Double

    init {
        val w0 = 2.0 * PI * 60.0 / 16_000.0
        val cosW0 = cos(w0)
        val alpha = sin(w0) / sqrt(2.0)
        val a0 = 1.0 + alpha
        hpfB0 = ((1.0 + cosW0) / 2.0) / a0
        hpfB1 = -(1.0 + cosW0) / a0
        hpfB2 = hpfB0
        hpfA1 = (-2.0 * cosW0) / a0
        hpfA2 = (1.0 - alpha) / a0
    }

    data class Result(
        val pcm: FloatArray,
        /** Estimated loudest-decile speech RMS of this audio before gain. */
        val speechLevel: Double,
    )

    fun normalize(pcm: FloatArray): FloatArray = normalizeWithLevel(pcm).pcm

    /**
     * High-pass filters (60 Hz) and normalizes [pcm] so its loudest speech decile
     * sits at [TARGET]. When [referenceLevel] is provided from an earlier segment of
     * the same dictation, a much quieter segment (e.g. a trailing pause or breath)
     * is prevented from boosting background noise all the way to [MAX_GAIN].
     */
    fun normalizeWithLevel(pcm: FloatArray, referenceLevel: Double = 0.0): Result {
        val frames = pcm.size / FRAME
        if (frames == 0) return Result(pcm, referenceLevel)
        val filtered = FloatArray(pcm.size)
        val energies = DoubleArray(frames)
        // Initialize filter state to the first sample so a DC offset doesn't create a step transient.
        var x1 = pcm[0].toDouble()
        var x2 = x1
        var y1 = 0.0
        var y2 = 0.0
        for (frame in 0 until frames) {
            var sum = 0.0
            val base = frame * FRAME
            for (i in 0 until FRAME) {
                val x = pcm[base + i].toDouble()
                val y = hpfB0 * x + hpfB1 * x1 + hpfB2 * x2 - hpfA1 * y1 - hpfA2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                filtered[base + i] = y.toFloat()
                sum += y * y
            }
            energies[frame] = sum / FRAME
        }
        // Filter any remaining tail samples shorter than one frame.
        for (i in frames * FRAME until pcm.size) {
            val x = pcm[i].toDouble()
            val y = hpfB0 * x + hpfB1 * x1 + hpfB2 * x2 - hpfA1 * y1 - hpfA2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            filtered[i] = y.toFloat()
        }
        energies.sort()
        // The loudest decile is speech whenever there is any, whatever the
        // share of pauses around it. Drop the very top ~2% of frames so a
        // single desk bump, cough, or mic tap cannot crush the gain.
        val loudest = maxOf(1, frames / 10)
        val trim = if (loudest > 2) minOf(loudest / 3, maxOf(1, frames / 50)) else 0
        val start = frames - loudest
        val end = frames - trim
        var sum = 0.0
        for (i in start until end) sum += energies[i]
        val level = sqrt(sum / (end - start))
        // If we already know how loud the speaker is, don't let a near-silent tail
        // amplify room hiss up to TARGET.
        val effectiveLevel = if (referenceLevel > 0.0 && level < referenceLevel * 0.25) {
            maxOf(level, referenceLevel * 0.5)
        } else {
            level
        }
        val gain = minOf(TARGET / maxOf(effectiveLevel, 1e-6), MAX_GAIN).toFloat()
        for (i in filtered.indices) {
            filtered[i] = softLimit(filtered[i] * gain)
        }
        val nextSpeechLevel = when {
            referenceLevel <= 0.0 -> level
            level >= referenceLevel * 0.25 -> referenceLevel * 0.7 + level * 0.3
            else -> referenceLevel
        }
        return Result(filtered, nextSpeechLevel)
    }

    /** Linear up to 0.9, then smooth tanh knee into (-1, 1) to avoid hard-clipping harmonics. */
    private fun softLimit(x: Float): Float {
        val a = abs(x)
        if (a <= 0.9f) return x
        val limited = 0.9 + 0.1 * tanh(((a - 0.9f) / 0.1f).toDouble())
        return if (x >= 0f) limited.toFloat() else (-limited).toFloat()
    }
}
