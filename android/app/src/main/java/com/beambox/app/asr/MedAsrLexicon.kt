package com.beambox.app.asr

import android.content.Context
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The words MedASR's corpus uses, as one sorted blob of lowercase UTF-8 that is
 * searched by prefix. Built by `tools/build_medasr_lexicon.py`, which documents
 * the layout. Prefixes narrow a range of word indices, so a binary search over
 * the blob answers what a trie would, without a quarter-million heap objects.
 */
internal class MedAsrLexicon(
    private val blob: ByteArray,
    private val offsets: IntArray,
    private val ranks: ByteArray,
) {
    val size: Int get() = ranks.size

    /** Every word. Searches start here and only ever narrow. */
    fun everything(): IntRange = 0 until size

    /**
     * The part of [within] holding words that start with the first [length]
     * bytes of [prefix], or null when no word does.
     */
    fun startingWith(within: IntRange, prefix: ByteArray, length: Int): IntRange? {
        if (within.isEmpty()) return null
        val limit = within.last + 1
        val first = bound(within.first, limit, prefix, length, inclusive = false)
        val last = bound(first, limit, prefix, length, inclusive = true)
        return if (first < last) first..last - 1 else null
    }

    /** True when the prefix that produced [range] is a whole word itself. */
    fun holdsWord(range: IntRange, length: Int): Boolean =
        !range.isEmpty() && offsets[range.first + 1] - offsets[range.first] == length

    /** 0 for the corpus's most common word, 255 for one only a word list knew. */
    fun rank(range: IntRange): Int = ranks[range.first].toInt() and 0xFF

    fun contains(word: ByteArray, length: Int): Boolean {
        val range = startingWith(everything(), word, length) ?: return false
        return holdsWord(range, length)
    }

    /** First index in [from, until) whose word sorts after the prefix. */
    private fun bound(
        from: Int,
        until: Int,
        prefix: ByteArray,
        length: Int,
        inclusive: Boolean,
    ): Int {
        var low = from
        var high = until
        while (low < high) {
            val middle = (low + high) ushr 1
            val order = compare(middle, prefix, length)
            if (order < 0 || (inclusive && order == 0)) low = middle + 1 else high = middle
        }
        return low
    }

    private fun compare(index: Int, prefix: ByteArray, length: Int): Int {
        val start = offsets[index]
        val wordLength = offsets[index + 1] - start
        for (position in 0 until minOf(wordLength, length)) {
            val order = (blob[start + position].toInt() and 0xFF) - (prefix[position].toInt() and 0xFF)
            if (order != 0) return order
        }
        // A word shorter than the prefix sorts before it. A longer word that
        // begins with the prefix is a match, which is exactly what a prefix
        // search is looking for.
        return if (wordLength < length) -1 else 0
    }

    companion object {
        const val ASSET = "medasr-lexicon.bin"
        private val MAGIC = "MLEX1".toByteArray(Charsets.US_ASCII)
        private const val HEADER_BYTES = 8

        fun fromAssets(context: Context): MedAsrLexicon =
            MedAsrFiles.open(context, ASSET).use { read(it) }

        fun read(input: InputStream): MedAsrLexicon {
            val bytes = input.readBytes()
            check(bytes.size > MAGIC.size + HEADER_BYTES) { "MedASR lexicon is truncated" }
            check(bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) { "Not a MedASR lexicon" }

            val header = ByteBuffer.wrap(bytes, MAGIC.size, HEADER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
            val count = header.int
            val blobLength = header.int
            val blobStart = MAGIC.size + HEADER_BYTES
            val offsetsStart = blobStart + blobLength
            val ranksStart = offsetsStart + (count + 1) * Int.SIZE_BYTES
            check(count >= 0 && blobLength >= 0 && ranksStart + count == bytes.size) {
                "MedASR lexicon header describes ${ranksStart + count} bytes, file has ${bytes.size}"
            }

            val offsets = IntArray(count + 1)
            ByteBuffer.wrap(bytes, offsetsStart, (count + 1) * Int.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(offsets)
            return MedAsrLexicon(
                blob = bytes.copyOfRange(blobStart, offsetsStart),
                offsets = offsets,
                ranks = bytes.copyOfRange(ranksStart, bytes.size),
            )
        }
    }
}
