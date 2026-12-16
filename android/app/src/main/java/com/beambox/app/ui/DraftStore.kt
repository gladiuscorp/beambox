package com.beambox.app.ui

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** What the text box held, kept on disk so a crash or process kill does not lose it. */
data class Draft(val transcript: String, val typedChars: Int)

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

    suspend fun save(draft: Draft) = withContext(Dispatchers.IO) {
        runCatching {
            if (draft.transcript.isEmpty()) {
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
