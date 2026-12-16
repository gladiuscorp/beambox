package com.beambox.app.ui

/** Keeps dictated Enter commands intact as recordings are appended and sent. */
internal object TranscriptText {
    fun hasContent(text: String): Boolean = text.isNotBlank() || '\n' in text

    fun append(existing: String, addition: String): String = when {
        existing.isEmpty() -> addition
        addition.isEmpty() -> existing
        existing.endsWith('\n') || addition.startsWith('\n') -> existing + addition
        else -> "$existing $addition"
    }
}
