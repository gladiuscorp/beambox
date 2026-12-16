package com.beambox.app.asr

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Packs words into the layout tools/build_medasr_lexicon.py writes. */
internal fun lexiconOf(vararg entries: Pair<String, Int>): MedAsrLexicon {
    val sorted = entries.sortedBy { it.first }
    val blob = sorted.joinToString("") { it.first }.toByteArray(Charsets.UTF_8)
    val buffer = ByteBuffer
        .allocate(5 + 8 + blob.size + (sorted.size + 1) * Int.SIZE_BYTES + sorted.size)
        .order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("MLEX1".toByteArray(Charsets.US_ASCII))
    buffer.putInt(sorted.size)
    buffer.putInt(blob.size)
    buffer.put(blob)
    var offset = 0
    buffer.putInt(offset)
    for ((word, _) in sorted) {
        offset += word.toByteArray(Charsets.UTF_8).size
        buffer.putInt(offset)
    }
    for ((_, rank) in sorted) buffer.put(rank.toByte())
    return MedAsrLexicon.read(ByteArrayInputStream(buffer.array()))
}
