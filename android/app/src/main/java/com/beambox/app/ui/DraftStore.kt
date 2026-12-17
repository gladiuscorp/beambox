package com.beambox.app.ui

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Unsent text, kept on disk so a crash or process kill does not lose it. Text that has been
 * typed on the computer is never kept, and nothing is kept with Clinical Safety Mode on or
 * "Save unsent text" off.
 */
data class Draft(val transcript: String, val typedChars: Int)

/**
 * What of [transcript] was never typed: everything after the first [typedChars]
 * characters. Only this is ever saved as a draft, so a restart cannot bring back
 * sent text as if it were new and type it twice.
 */
fun unsentPart(transcript: String, typedChars: Int): String =
    transcript.substring(typedChars.coerceIn(0, transcript.length))

/**
 * Persists the transcript in app-private storage. Writes go to a temp file and
 * are renamed into place, so a crash mid-write leaves the previous draft intact.
 */
class DraftStore(context: Context) {
    private val file = File(context.filesDir, "draft.json")
    private val tmp = File(context.filesDir, "draft.json.tmp")

    suspend fun load(): Draft? = withContext(Dispatchers.IO) {
        runCatching {
            if (!file.exists()) return@runCatching null
            val o = JSONObject(file.readText())
            val text = o.optString("transcript", "")
            Draft(text, o.optInt("typedChars", 0).coerceIn(0, text.length))
        }.onFailure { Log.w("beambox-draft", "Could not read draft", it) }.getOrNull()
    }

    /** Removes the saved draft and any half-written temp copy. */
    suspend fun delete() = withContext(Dispatchers.IO) {
        tmp.delete()
        file.delete()
    }

    suspend fun save(draft: Draft) = withContext(Dispatchers.IO) {
        runCatching {
            if (draft.transcript.isEmpty()) {
                tmp.delete()
                file.delete()
                return@runCatching
            }
            val json = JSONObject()
                .put("transcript", draft.transcript)
                .put("typedChars", draft.typedChars)
                .toString()
            tmp.writeText(json)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }.onFailure { Log.w("beambox-draft", "Could not save draft", it) }
    }
}
