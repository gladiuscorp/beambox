package com.beambox.app.asr

import android.content.Context
import java.io.File
import java.io.InputStream

/**
 * MedASR's companion files live in app-private storage once installed, whether
 * they were copied from this APK or downloaded. Reading from there keeps one
 * code path for both editions; the asset fallback serves tests and builds
 * that have not installed yet.
 */
internal object MedAsrFiles {
    fun open(context: Context, name: String): InputStream {
        val installed = File(File(context.filesDir, "models"), name)
        return if (installed.isFile) installed.inputStream() else context.assets.open(name)
    }
}
