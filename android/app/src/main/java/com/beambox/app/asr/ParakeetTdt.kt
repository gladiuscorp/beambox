package com.beambox.app.asr

import java.io.File

/** SentencePiece pieces as `vocab.txt` lists them: one `piece id` pair per line. */
internal class ParakeetVocab(private val pieces: Array<String>) {
    val size: Int get() = pieces.size
    val blank: Int = pieces.indexOf(BLANK).also { require(it >= 0) { "Vocabulary has no $BLANK" } }

    fun decode(ids: IntArray): String = buildString {
        for (id in ids) {
            val piece = pieces.getOrNull(id) ?: continue
            if (piece == BLANK || piece == UNKNOWN) continue
            append(piece.replace(WORD_START, ' '))
        }
    }.trim().replace(Regex(" {2,}"), " ")

    companion object {
        private const val BLANK = "<blk>"
        private const val UNKNOWN = "<unk>"
        private const val WORD_START = '▁'

        fun parse(lines: List<String>): ParakeetVocab {
            val byId = HashMap<Int, String>()
            for (line in lines) {
                if (line.isBlank()) continue
                val split = line.lastIndexOf(' ')
                require(split > 0) { "Malformed vocabulary line: $line" }
                byId[line.substring(split + 1).trim().toInt()] = line.substring(0, split)
            }
            return ParakeetVocab(Array(byId.size) { id -> checkNotNull(byId[id]) { "Vocabulary skips id $id" } })
        }

        fun load(file: File) = parse(file.readLines())
    }
}

/**
 * Greedy Token-and-Duration Transducer search. Each joint call scores the next
 * piece and how many encoder frames it covers, so silence and long sounds skip
 * ahead instead of being visited frame by frame.
 *
 * [step] runs the prediction and joint networks for one encoder frame given the
 * last emitted piece and returns `vocab + durations` scores; [accept] adopts the
 * prediction-network state that call produced. The state only advances on a
 * real piece, which is what keeps a blank from changing the context.
 */
internal class ParakeetTdtSearch(
    private val blank: Int,
    private val vocabSize: Int,
    private val durations: IntArray = intArrayOf(0, 1, 2, 3, 4),
    private val maxSymbolsPerFrame: Int = 10,
) {
    fun decode(frames: Int, step: (frame: Int, previous: Int) -> FloatArray, accept: () -> Unit): IntArray {
        val out = ArrayList<Int>()
        var previous = blank
        var frame = 0
        var emittedHere = 0
        while (frame < frames) {
            val scores = step(frame, previous)
            check(scores.size == vocabSize + durations.size) {
                "Joint returned ${scores.size} scores; expected ${vocabSize + durations.size}"
            }
            val token = argMax(scores, 0, vocabSize)
            val skip = durations[argMax(scores, vocabSize, scores.size) - vocabSize]
            if (token != blank) {
                accept()
                out += token
                previous = token
                emittedHere++
            }
            when {
                skip > 0 -> { frame += skip; emittedHere = 0 }
                // A blank with zero duration would loop forever; the
                // per-frame cap stops a runaway repetition the same way.
                token == blank || emittedHere >= maxSymbolsPerFrame -> { frame++; emittedHere = 0 }
            }
        }
        return out.toIntArray()
    }

    private fun argMax(scores: FloatArray, from: Int, until: Int): Int {
        var best = from
        for (i in from + 1 until until) if (scores[i] > scores[best]) best = i
        return best
    }
}
