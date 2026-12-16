package com.beambox.app.asr

import android.content.Context
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * Google's MedASR 6-gram over the model's own word pieces, pruned to phone size
 * by `tools/build_medasr_lm.py`, which documents the layout.
 *
 * Each order holds its n-grams as sorted keys of (position of the context in
 * the order below) * vocabulary + piece, so finding an n-gram is a short chain
 * of binary searches and the whole model is a few flat arrays. Scores are
 * natural logs with standard backoff.
 */
internal class MedAsrLanguageModel(
    val order: Int,
    private val vocabulary: Int,
    /** Keys per order; index 0 (unigrams) is unused because order 1 is dense by piece. */
    private val keys: Array<IntArray>,
    private val probabilityCodes: Array<ByteArray>,
    private val backoffCodes: Array<ByteArray>,
    private val probabilityLevels: Array<FloatArray>,
    private val backoffLevels: Array<FloatArray>,
) {
    private val stateMask = (1L shl (STATE_BITS * (order - 1))) - 1

    /** The state before any piece: a sentence start. */
    val start: Long get() = next(0L, MedAsrTokenizer.SENTENCE_START)

    /** The state after [piece], which keeps only the pieces a longer n-gram could use. */
    fun next(state: Long, piece: Int): Long = ((state shl STATE_BITS) or (piece + 1L)) and stateMask

    /** ln P(piece | the pieces packed into [state]). */
    fun score(state: Long, piece: Int): Double {
        require(piece in 0 until vocabulary) { "Piece $piece is outside the model" }
        val context = unpack(state)
        var backoff = 0.0
        // Longest context first; each one the model lacks backs off for free.
        for (start in 0..context.size) {
            val order = context.size - start + 1
            if (order == 1) return backoff + probability(1, piece)
            val contextIndex = indexOf(context, start)
            if (contextIndex < 0) continue
            val found = find(order, contextIndex, piece)
            if (found >= 0) return backoff + probability(order, found)
            backoff += backoffLevels[order - 2][backoffCodes[order - 2][contextIndex].toInt() and 0xFF]
        }
        error("Order 1 always answers")
    }

    private fun probability(order: Int, index: Int): Double =
        probabilityLevels[order - 1][probabilityCodes[order - 1][index].toInt() and 0xFF].toDouble()

    /** Position of `context[from..]` in its order's table, or -1 when the model lacks it. */
    private fun indexOf(context: IntArray, from: Int): Int {
        var index = context[from]
        for (position in from + 1 until context.size) {
            index = find(position - from + 1, index, context[position])
            if (index < 0) return -1
        }
        return index
    }

    private fun find(order: Int, contextIndex: Int, piece: Int): Int {
        val found = Arrays.binarySearch(keys[order - 1], contextIndex * vocabulary + piece)
        return if (found >= 0) found else -1
    }

    private fun unpack(state: Long): IntArray {
        var length = 0
        var rest = state
        while (rest != 0L) {
            length++
            rest = rest ushr STATE_BITS
        }
        return IntArray(length) { position ->
            val shift = STATE_BITS * (length - 1 - position)
            ((state ushr shift) and STATE_PIECE_MASK).toInt() - 1
        }
    }

    companion object {
        const val ASSET = "medasr-lm.bin"
        private val MAGIC = "MLM1".toByteArray(Charsets.US_ASCII)
        private const val LEVELS = 256
        private const val MAX_ORDER = 6
        private const val STATE_BITS = 10
        private const val STATE_PIECE_MASK = (1L shl STATE_BITS) - 1

        fun fromAssets(context: Context): MedAsrLanguageModel =
            MedAsrFiles.open(context, ASSET).use { read(it) }

        fun read(input: InputStream): MedAsrLanguageModel {
            val bytes = input.readBytes()
            check(bytes.size > MAGIC.size + 8 && bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) {
                "Not a MedASR language model"
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.position(MAGIC.size)
            val order = buffer.int
            val vocabulary = buffer.int
            // Pieces are packed ten bits apiece into a Long state; keys must fit an Int.
            check(order in 1..MAX_ORDER && vocabulary in 1 until (1 shl STATE_BITS)) {
                "Unsupported MedASR language model: order $order over $vocabulary pieces"
            }
            val counts = IntArray(order) { buffer.int }
            check(counts[0] == vocabulary && counts.all { it >= 0 }) { "MedASR language model counts are corrupt" }
            val probabilityLevels = Array(order) { FloatArray(LEVELS) { buffer.float } }
            val backoffLevels = Array(order) { FloatArray(LEVELS) { buffer.float } }

            val keys = Array(order) { IntArray(0) }
            val probabilityCodes = Array(order) { ByteArray(0) }
            val backoffCodes = Array(order) { ByteArray(0) }
            for (n in 1..order) {
                val count = counts[n - 1]
                if (n > 1) {
                    check(buffer.remaining() >= count * Int.SIZE_BYTES) { "MedASR language model is truncated" }
                    keys[n - 1] = IntArray(count).also { buffer.asIntBuffer().get(it) }
                    buffer.position(buffer.position() + count * Int.SIZE_BYTES)
                }
                probabilityCodes[n - 1] = ByteArray(count).also { buffer.get(it) }
                if (n < order) backoffCodes[n - 1] = ByteArray(count).also { buffer.get(it) }
            }
            check(!buffer.hasRemaining()) { "MedASR language model has ${buffer.remaining()} trailing bytes" }
            return MedAsrLanguageModel(order, vocabulary, keys, probabilityCodes, backoffCodes, probabilityLevels, backoffLevels)
        }
    }
}
