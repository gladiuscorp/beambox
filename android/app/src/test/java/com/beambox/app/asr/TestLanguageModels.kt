package com.beambox.app.asr

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Packs n-grams into the layout tools/build_medasr_lm.py writes. Every value is
 * its own quantization level, so scores come back exactly as given.
 *
 * [ngrams] maps piece ids, oldest first, to (ln probability, ln backoff).
 * Unigrams missing from it score [unknown].
 */
internal fun languageModelOf(
    order: Int,
    vocabulary: Int,
    unknown: Float,
    ngrams: Map<List<Int>, Pair<Float, Float>>,
): MedAsrLanguageModel {
    val byOrder = (1..order).map { n ->
        ngrams.filterKeys { it.size == n }.entries
            .sortedWith { a, b -> compareLists(a.key, b.key) }
    }
    val probabilityLevels = byOrder.map { entries ->
        (entries.map { it.value.first } + unknown).distinct().sorted()
    }
    val backoffLevels = byOrder.map { entries ->
        listOf(0f) + entries.map { it.value.second }.filter { it != 0f }.distinct().sorted()
    }
    require(probabilityLevels.all { it.size <= 256 } && backoffLevels.all { it.size <= 256 })

    val counts = IntArray(order) { n -> if (n == 0) vocabulary else byOrder[n].size }
    val size = 4 + 8 + 4 * order + 2 * order * 256 * 4 + 2 * vocabulary +
        (2..order).sumOf { n -> counts[n - 1] * (4 + 1 + if (n < order) 1 else 0) }
    val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("MLM1".toByteArray(Charsets.US_ASCII))
    buffer.putInt(order)
    buffer.putInt(vocabulary)
    counts.forEach(buffer::putInt)
    for (levels in probabilityLevels) repeat(256) { buffer.putFloat(levels.getOrElse(it) { 0f }) }
    for (levels in backoffLevels) repeat(256) { buffer.putFloat(levels.getOrElse(it) { 0f }) }

    val unigrams = byOrder[0].associate { it.key[0] to it.value }
    for (piece in 0 until vocabulary) {
        buffer.put(probabilityLevels[0].indexOf(unigrams[piece]?.first ?: unknown).toByte())
    }
    for (piece in 0 until vocabulary) {
        buffer.put(backoffLevels[0].indexOf(unigrams[piece]?.second ?: 0f).toByte())
    }
    for (n in 2..order) {
        val entries = byOrder[n - 1]
        val contexts = byOrder[n - 2].map { it.key }
        for (entry in entries) {
            val context = entry.key.dropLast(1)
            val position = if (n == 2) context[0] else contexts.indexOf(context)
            require(position >= 0) { "${entry.key} has no context in the model" }
            buffer.putInt(position * vocabulary + entry.key.last())
        }
        for (entry in entries) buffer.put(probabilityLevels[n - 1].indexOf(entry.value.first).toByte())
        if (n < order) {
            for (entry in entries) buffer.put(backoffLevels[n - 1].indexOf(entry.value.second).toByte())
        }
    }
    check(!buffer.hasRemaining())
    return MedAsrLanguageModel.read(ByteArrayInputStream(buffer.array()))
}

private fun compareLists(a: List<Int>, b: List<Int>): Int {
    for (i in 0 until minOf(a.size, b.size)) {
        if (a[i] != b[i]) return a[i].compareTo(b[i])
    }
    return a.size.compareTo(b.size)
}
