package com.beambox.app.ui

/**
 * What one press of Send should type, given how much of the transcript the computer already
 * holds.
 *
 * Normally that is only the new part, so dictating more and sending again appends rather than
 * duplicating. But once everything has been typed, a further press used to compute an empty
 * string and quietly do nothing while the button still looked live. A press with nothing new
 * now means "type it again" — into another field, or because the first copy landed in the
 * wrong window.
 */
data class SendPlan(val text: String, val resending: Boolean) {
    companion object {
        fun of(transcript: String, typedChars: Int): SendPlan {
            val unsent = transcript.substring(typedChars.coerceIn(0, transcript.length))
            val resending = !TranscriptText.hasContent(unsent)
            return SendPlan(text = if (resending) transcript else unsent, resending = resending)
        }
    }
}

/**
 * Splits [text] into pieces of at most [maxBytes] UTF-8 bytes, so a long dictation can go to
 * the bridge as several commits. Breaks after the last whitespace that fits, falling back to a
 * code-point boundary for a run with no spaces. Concatenating the pieces gives back [text].
 */
fun splitForBridge(text: String, maxBytes: Int): List<String> {
    if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return listOf(text)
    val pieces = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var bytes = 0
        var end = start
        var lastBreak = -1
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val len = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + len > maxBytes) break
            bytes += len
            end += Character.charCount(cp)
            if (Character.isWhitespace(cp)) lastBreak = end
        }
        if (end < text.length && lastBreak > start) end = lastBreak
        pieces += text.substring(start, end)
        start = end
    }
    return pieces
}
