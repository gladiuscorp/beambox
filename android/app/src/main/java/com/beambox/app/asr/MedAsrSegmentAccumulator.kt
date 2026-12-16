package com.beambox.app.asr

/** Collects pause-delimited CTC results without overlapping or losing the final tail. */
internal class MedAsrSegmentAccumulator {
    private val rawParts = ArrayList<String>()

    var processedSamples: Int = 0
        private set

    /** Trailing LM state from the last committed segment, or 0 before any speech. */
    var lmState: Long = 0L
        private set

    /** Smoothed pre-gain speech RMS from committed segments, or 0 before any speech. */
    var speechLevel: Double = 0.0
        private set

    fun commit(
        endSample: Int,
        rawText: String,
        nextLmState: Long = 0L,
        nextSpeechLevel: Double = 0.0,
    ) {
        require(endSample >= processedSamples) { "MedASR segments must be committed in order" }
        processedSamples = endSample
        val trimmed = rawText.trim()
        if (trimmed.isNotEmpty()) {
            rawParts.add(trimmed)
            if (nextLmState != 0L) lmState = nextLmState
            if (nextSpeechLevel > 0.0) speechLevel = nextSpeechLevel
        }
    }

    fun remaining(fullPcm: FloatArray): FloatArray {
        val start = processedSamples.coerceIn(0, fullPcm.size)
        return fullPcm.copyOfRange(start, fullPcm.size)
    }

    fun merge(finalRawText: String): String = buildList {
        addAll(rawParts)
        finalRawText.trim().takeIf { it.isNotEmpty() }?.let(::add)
    }.joinToString(" ")
}
