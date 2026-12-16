package com.beambox.app.asr

/** Thin 1:1 mapping of the JNI entry points in whisper_jni.cpp. */
object WhisperNative {
    init { System.loadLibrary("beambox_whisper") }

    external fun init(modelPath: String, nativeLibraryDir: String, useGpu: Boolean): Long
    external fun free(handle: Long)
    external fun cancel(handle: Long)
    external fun transcribe(
        handle: Long,
        pcm: FloatArray,
        language: String,
        initialPrompt: String?,
        beamSize: Int,
        threads: Int,
        audioCtx: Int,
    ): String
    external fun systemInfo(): String
}
