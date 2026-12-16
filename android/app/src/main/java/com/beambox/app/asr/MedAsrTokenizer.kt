package com.beambox.app.asr

import android.content.Context
import org.json.JSONObject

internal class MedAsrTokenizer(private val pieces: List<String>) {

    /** A piece greedy decoding kept, and the frame that produced it. */
    data class Emission(val frame: Int, val id: Int, val text: String, val endFrame: Int = frame + 1)

    val size: Int get() = pieces.size

    fun piece(id: Int): String? = pieces.getOrNull(id)

    /**
     * CTC collapse: a piece repeated across frames counts once, and blanks,
     * sentence markers and unknown pieces drop out. The frame each survivor came
     * from is kept, so the repair can go back to the alternatives for one word.
     */
    fun emissions(frameIds: IntArray): List<Emission> {
        val emissions = ArrayList<Emission>()
        var previous = -1
        for (frame in frameIds.indices) {
            val id = frameIds[frame]
            if (id == previous) {
                if (emissions.lastOrNull()?.id == id) {
                    emissions[emissions.lastIndex] = emissions.last().copy(endFrame = frame + 1)
                }
                continue
            }
            previous = id
            // CTC blank plus beginning/end markers. The upstream decoder leaves
            // </s> visible by default; suppressing it is correct for dictation.
            // <unk> would otherwise reach the computer as a stray "�".
            if (id in BLANK..UNKNOWN) continue
            val piece = pieces.getOrNull(id) ?: continue
            emissions += Emission(frame, id, piece)
        }
        return emissions
    }

    fun decode(frameIds: IntArray): String =
        render(emissions(frameIds).joinToString("") { it.text })

    companion object {
        const val BLANK = 0
        const val SENTENCE_START = 1
        const val END = 2
        const val UNKNOWN = 3
        const val WORD_START = '▁'

        /** Word-start markers become the spaces they stand for. */
        fun render(pieces: String): String = pieces.replace(WORD_START, ' ').trim()

        // Braces escaped even inside classes: Android's ICU parser is stricter
        // than the desktop JVM's, which is how SpokenPunctuation once crashed.
        private val NOTE = Regex("""\s*[\[\{(]\s*(?:unintelligible|inaudible)\s*[\]\})]""", RegexOption.IGNORE_CASE)
        /** Square brackets hold uppercase headers, so a lowercase "[un…]" is a note's fragment. */
        private val NOTE_FRAGMENT = Regex("""\s*\[\s*(?:un|in)[a-z]*\s*\]""")

        /**
         * Drops the note human transcribers write for audio they could not make
         * out, which MedASR learned along with everything else. Nobody dictates
         * it, and it has no place in the text typed into a record.
         */
        fun withoutNotes(text: String): String =
            NOTE_FRAGMENT.replace(NOTE.replace(text, ""), "").trim()

        /** Any lowercase square-bracket text, closed or not: a note rather than a header. */
        private val SQUARE_NOTE = Regex("""\[[a-z][^\]]*\]?""")

        /** True when [text] holds something a person said, not just notes and punctuation. */
        fun speaks(text: String): Boolean =
            SQUARE_NOTE.replace(NOTE.replace(text, ""), "").any(Char::isLetterOrDigit)

        fun fromAssets(context: Context): MedAsrTokenizer {
            val json = MedAsrFiles.open(context, "medasr-tokenizer.json")
                .bufferedReader().use { it.readText() }
            val vocab = JSONObject(json).getJSONObject("model").getJSONArray("vocab")
            val pieces = ArrayList<String>(vocab.length())
            for (index in 0 until vocab.length()) {
                pieces += vocab.getJSONArray(index).getString(0)
            }
            return MedAsrTokenizer(pieces)
        }
    }
}
