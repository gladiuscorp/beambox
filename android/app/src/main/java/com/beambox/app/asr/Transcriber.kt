package com.beambox.app.asr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Owns the native whisper context. Loading `medium` costs seconds and hundreds
 * of MB, so the context is kept alive between dictations and only rebuilt when
 * the selected model actually changes.
 */
class Transcriber(private val nativeLibraryDir: String) : AutoCloseable {

    private val lock = ReentrantLock()
    private val cancelLock = Any()
    @Volatile private var handle: Long = 0
    private var loadedPath: String? = null

    val isLoaded: Boolean get() = handle != 0L

    suspend fun load(modelFile: File): Result<Unit> = withContext(Dispatchers.Default) {
        lock.withLock {
            if (loadedPath == modelFile.absolutePath && handle != 0L) return@withLock Result.success(Unit)
            releaseLocked()
            val h = WhisperNative.init(
                modelFile.absolutePath,
                nativeLibraryDir,
                useGpu = false,
            )
            if (h == 0L) {
                Result.failure(IllegalStateException("Could not load ${modelFile.name}"))
            } else {
                handle = h
                loadedPath = modelFile.absolutePath
                Result.success(Unit)
            }
        }
    }

    suspend fun transcribe(
        pcm: FloatArray,
        language: String,
        vocabularyPrompt: String?,
        beamSize: Int,
        threads: Int,
        audioCtx: Int = 0,
    ): Result<String> = withContext(Dispatchers.Default) {
        lock.withLock {
            if (handle == 0L) return@withLock Result.failure(IllegalStateException("No model loaded"))
            runCatching {
                WhisperNative.transcribe(
                    handle, pcm, language, vocabularyPrompt, beamSize, threads, audioCtx,
                )
            }
        }
    }

    fun cancel() = synchronized(cancelLock) {
        val h = handle
        if (h != 0L) WhisperNative.cancel(h)
    }

    override fun close() {
        cancel()
        lock.withLock { releaseLocked() }
    }

    private fun releaseLocked() {
        val h = synchronized(cancelLock) {
            val current = handle
            handle = 0
            current
        }
        if (h != 0L) WhisperNative.free(h)
        loadedPath = null
    }
}
