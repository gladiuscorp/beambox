package com.beambox.app.audio

/** Energy gate for pause detection; never learn the speaker as background noise. */
internal class SpeechActivityDetector {
    private var noiseFloor = 0.001f

    fun isSpeech(rms: Float): Boolean {
        val speaking = rms > maxOf(0.003f, noiseFloor * 3f)
        if (!speaking) {
            val weight = if (rms < noiseFloor) 0.1f else 0.005f
            noiseFloor += weight * (rms - noiseFloor)
        }
        return speaking
    }
}
