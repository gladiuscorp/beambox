package com.beambox.app.asr

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/** Log-mel frontend matching Transformers' LASRFeatureExtractor. */
internal object MedAsrFeatureExtractor {
    const val SAMPLE_RATE = 16_000
    private const val WIN_LENGTH = 400
    private const val HOP_LENGTH = 160
    private const val FFT_SIZE = 512
    const val MEL_BINS = 128
    private const val SPECTRUM_BINS = FFT_SIZE / 2 + 1

    data class Features(val values: FloatArray, val frameCount: Int)

    private val window = DoubleArray(WIN_LENGTH) { index ->
        0.5 - 0.5 * cos(2.0 * PI * index / (WIN_LENGTH - 1))
    }

    /** Each frequency bin intersects no more than two adjacent mel triangles. */
    private val sparseMel = buildSparseMelWeights()

    fun extract(pcm: FloatArray): Features {
        require(pcm.size >= WIN_LENGTH) { "Audio is too short for MedASR" }
        val frames = 1 + (pcm.size - WIN_LENGTH) / HOP_LENGTH
        val output = FloatArray(frames * MEL_BINS)
        val real = DoubleArray(FFT_SIZE)
        val imaginary = DoubleArray(FFT_SIZE)
        val mel = DoubleArray(MEL_BINS)

        for (frame in 0 until frames) {
            val offset = frame * HOP_LENGTH
            for (i in 0 until WIN_LENGTH) real[i] = pcm[offset + i] * window[i]
            Arrays.fill(real, WIN_LENGTH, FFT_SIZE, 0.0)
            Arrays.fill(imaginary, 0.0)
            fft(real, imaginary)
            Arrays.fill(mel, 0.0)

            for (bin in 0 until SPECTRUM_BINS) {
                val power = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                val weights = sparseMel[bin]
                if (weights.firstIndex >= 0) mel[weights.firstIndex] += power * weights.firstWeight
                if (weights.secondIndex >= 0) mel[weights.secondIndex] += power * weights.secondWeight
            }
            val outputOffset = frame * MEL_BINS
            for (melBin in 0 until MEL_BINS) {
                output[outputOffset + melBin] = ln(max(mel[melBin], 1e-5)).toFloat()
            }
        }
        return Features(output, frames)
    }

    private data class SparseWeights(
        val firstIndex: Int = -1,
        val firstWeight: Double = 0.0,
        val secondIndex: Int = -1,
        val secondWeight: Double = 0.0,
    )

    private fun buildSparseMelWeights(): Array<SparseWeights> {
        fun hertzToKaldiMel(hertz: Double) = 1127.0 * ln(1.0 + hertz / 700.0)
        val edges = DoubleArray(MEL_BINS + 2) { index ->
            val low = hertzToKaldiMel(125.0)
            val high = hertzToKaldiMel(7500.0)
            low + (high - low) * index / (MEL_BINS + 1)
        }
        return Array(SPECTRUM_BINS) { spectrumBin ->
            // The reference implementation explicitly excludes the DC bin.
            if (spectrumBin == 0) return@Array SparseWeights()
            val hertz = (SAMPLE_RATE / 2.0) * spectrumBin / (SPECTRUM_BINS - 1)
            val mel = hertzToKaldiMel(hertz)
            var firstIndex = -1
            var firstWeight = 0.0
            var secondIndex = -1
            var secondWeight = 0.0
            for (melBin in 0 until MEL_BINS) {
                val lower = (mel - edges[melBin]) / (edges[melBin + 1] - edges[melBin])
                val upper = (edges[melBin + 2] - mel) / (edges[melBin + 2] - edges[melBin + 1])
                val weight = max(0.0, minOf(lower, upper))
                if (weight > 0.0) {
                    if (firstIndex < 0) {
                        firstIndex = melBin
                        firstWeight = weight
                    } else {
                        secondIndex = melBin
                        secondWeight = weight
                    }
                }
            }
            SparseWeights(firstIndex, firstWeight, secondIndex, secondWeight)
        }
    }

    /** In-place radix-2 FFT; the input is real but the general form keeps the code compact. */
    private fun fft(real: DoubleArray, imaginary: DoubleArray) {
        var j = 0
        for (i in 1 until FFT_SIZE) {
            var bit = FFT_SIZE shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val r = real[i]
                real[i] = real[j]
                real[j] = r
                val im = imaginary[i]
                imaginary[i] = imaginary[j]
                imaginary[j] = im
            }
        }

        var length = 2
        while (length <= FFT_SIZE) {
            val angle = -2.0 * PI / length
            val stepReal = cos(angle)
            val stepImaginary = sin(angle)
            var start = 0
            while (start < FFT_SIZE) {
                var weightReal = 1.0
                var weightImaginary = 0.0
                for (i in 0 until length / 2) {
                    val even = start + i
                    val odd = even + length / 2
                    val oddReal = real[odd] * weightReal - imaginary[odd] * weightImaginary
                    val oddImaginary = real[odd] * weightImaginary + imaginary[odd] * weightReal
                    real[odd] = real[even] - oddReal
                    imaginary[odd] = imaginary[even] - oddImaginary
                    real[even] += oddReal
                    imaginary[even] += oddImaginary
                    val nextReal = weightReal * stepReal - weightImaginary * stepImaginary
                    weightImaginary = weightReal * stepImaginary + weightImaginary * stepReal
                    weightReal = nextReal
                }
                start += length
            }
            length = length shl 1
        }
    }
}
