package com.beambox.app.asr

/**
 * What the model thought each frame could be: the [perFrame] best pieces and
 * their log probabilities, best first. The exported graph ends in LogSoftmax
 * and TopK, so rank 0 is exactly what greedy decoding used to emit.
 */
internal class MedAsrAlternatives(
    private val ids: IntArray,
    private val logProbs: FloatArray,
    val frames: Int,
    val perFrame: Int,
) {
    init {
        require(ids.size == frames * perFrame && logProbs.size == ids.size) {
            "MedASR returned ${ids.size} ids and ${logProbs.size} scores for $frames frames"
        }
    }

    fun id(frame: Int, rank: Int): Int = ids[frame * perFrame + rank]

    fun logProb(frame: Int, rank: Int): Float = logProbs[frame * perFrame + rank]

    /** The greedy path, which is what the transcript says before any repair. */
    fun bestIds(): IntArray = IntArray(frames) { frame -> id(frame, 0) }
}
