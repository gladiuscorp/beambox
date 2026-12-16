package com.beambox.app.asr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Final-pass NVIDIA Parakeet TDT inference through ONNX Runtime: the NeMo mel
 * frontend, the FastConformer encoder, then a greedy TDT search that calls the
 * small prediction-and-joint graph once per emitted piece or skipped span.
 */
class ParakeetTranscriber : AutoCloseable {
    private class Loaded(
        val path: String,
        val options: OrtSession.SessionOptions,
        val frontend: OrtSession,
        val encoder: OrtSession,
        val joint: OrtSession,
        val vocab: ParakeetVocab,
    ) : AutoCloseable {
        override fun close() {
            frontend.close(); encoder.close(); joint.close(); options.close()
        }
    }

    private val environment = OrtEnvironment.getEnvironment()
    private val lock = ReentrantLock()
    private var loaded: Loaded? = null
    private val activeRun = AtomicReference<OrtSession.RunOptions?>(null)
    @Volatile private var cancelled = false

    val isLoaded: Boolean get() = loaded != null

    suspend fun load(
        encoder: File,
        joint: File,
        frontend: File,
        vocab: File,
        threads: Int,
    ): Result<Unit> = withContext(Dispatchers.Default) {
        lock.withLock {
            if (loaded?.path == encoder.absolutePath) return@withLock Result.success(Unit)
            releaseLocked()
            runCatching {
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val opened = ArrayList<OrtSession>()
                try {
                    fun open(f: File) = environment.createSession(f.absolutePath, options).also(opened::add)
                    loaded = Loaded(
                        path = encoder.absolutePath,
                        options = options,
                        frontend = open(frontend),
                        encoder = open(encoder),
                        joint = open(joint),
                        vocab = ParakeetVocab.load(vocab),
                    )
                } catch (error: Throwable) {
                    opened.forEach { it.close() }
                    options.close()
                    throw error
                }
            }
        }
    }

    suspend fun transcribe(pcm: FloatArray): Result<String> = withContext(Dispatchers.Default) {
        lock.withLock {
            val model = loaded
                ?: return@withLock Result.failure(IllegalStateException("No Parakeet model loaded"))
            cancelled = false
            runCatching {
                val startedAt = SystemClock.elapsedRealtime()
                val encoded = encode(model, pcm)
                val encodedAt = SystemClock.elapsedRealtime()
                val ids = search(model, encoded)
                model.vocab.decode(ids).also {
                    Log.d(
                        "beambox-perf",
                        "Parakeet internals: frontend+encoder=${encodedAt - startedAt}ms, " +
                            "search=${SystemClock.elapsedRealtime() - encodedAt}ms, " +
                            "frames=${encoded.frames}, pieces=${ids.size}",
                    )
                }
            }
        }
    }

    /** Encoder output, one contiguous [HIDDEN] vector per frame. */
    private class Encoded(val values: FloatArray, val frames: Int)

    private fun encode(model: Loaded, pcm: FloatArray): Encoded {
        val wave = OnnxTensor.createTensor(environment, FloatBuffer.wrap(pcm), longArrayOf(1, pcm.size.toLong()))
        val waveLength = OnnxTensor.createTensor(environment, LongBuffer.wrap(longArrayOf(pcm.size.toLong())), longArrayOf(1))
        return wave.use { waveLength.use {
            run(model.frontend, mapOf("waveforms" to wave, "waveforms_lens" to waveLength)).use { features ->
                val audio = features.get("features").get() as OnnxTensor
                val audioLength = features.get("features_lens").get() as OnnxTensor
                run(model.encoder, mapOf("audio_signal" to audio, "length" to audioLength)).use { out ->
                    val hidden = out.get("outputs").get() as OnnxTensor
                    val shape = (hidden.info as TensorInfo).shape
                    check(shape.size == 3 && shape[0] == 1L && shape[1] == HIDDEN.toLong()) {
                        "Unexpected Parakeet encoder shape ${shape.contentToString()}"
                    }
                    val total = shape[2].toInt()
                    val valid = ((out.get("encoded_lengths").get() as OnnxTensor).longBuffer.get(0)).toInt()
                        .coerceIn(0, total)
                    // [1, HIDDEN, T] → frame-major, so each joint call reads one slice.
                    val src = hidden.floatBuffer
                    val values = FloatArray(valid * HIDDEN)
                    for (d in 0 until HIDDEN) {
                        val row = d * total
                        for (t in 0 until valid) values[t * HIDDEN + d] = src.get(row + t)
                    }
                    Encoded(values, valid)
                }
            }
        } }
    }

    private fun search(model: Loaded, encoded: Encoded): IntArray {
        val stateShape = longArrayOf(2, 1, STATE.toLong())
        var state1 = FloatArray(2 * STATE)
        var state2 = FloatArray(2 * STATE)
        var next1 = state1
        var next2 = state2
        val frame = FloatArray(HIDDEN)
        val length = OnnxTensor.createTensor(environment, IntBuffer.wrap(intArrayOf(1)), longArrayOf(1))
        return length.use {
            ParakeetTdtSearch(blank = model.vocab.blank, vocabSize = model.vocab.size).decode(
                frames = encoded.frames,
                step = { t, previous ->
                    check(!cancelled) { "Cancelled" }
                    System.arraycopy(encoded.values, t * HIDDEN, frame, 0, HIDDEN)
                    val inputs = mapOf(
                        "encoder_outputs" to OnnxTensor.createTensor(
                            environment, FloatBuffer.wrap(frame), longArrayOf(1, HIDDEN.toLong(), 1),
                        ),
                        "targets" to OnnxTensor.createTensor(
                            environment, IntBuffer.wrap(intArrayOf(previous)), longArrayOf(1, 1),
                        ),
                        "target_length" to length,
                        "input_states_1" to OnnxTensor.createTensor(environment, FloatBuffer.wrap(state1), stateShape),
                        "input_states_2" to OnnxTensor.createTensor(environment, FloatBuffer.wrap(state2), stateShape),
                    )
                    try {
                        model.joint.run(inputs).use { out ->
                            next1 = floats(out.get("output_states_1").get() as OnnxTensor)
                            next2 = floats(out.get("output_states_2").get() as OnnxTensor)
                            floats(out.get("outputs").get() as OnnxTensor)
                        }
                    } finally {
                        inputs.forEach { (name, tensor) -> if (name != "target_length") tensor.close() }
                    }
                },
                accept = { state1 = next1; state2 = next2 },
            )
        }
    }

    private fun run(session: OrtSession, inputs: Map<String, OnnxTensor>): OrtSession.Result =
        OrtSession.RunOptions().use { options ->
            activeRun.set(options)
            try {
                check(!cancelled) { "Cancelled" }
                session.run(inputs, options)
            } finally {
                activeRun.compareAndSet(options, null)
            }
        }

    private fun floats(tensor: OnnxTensor): FloatArray {
        val buffer = tensor.floatBuffer
        return FloatArray(buffer.remaining()).also(buffer::get)
    }

    fun cancel() {
        cancelled = true
        runCatching { activeRun.get()?.setTerminate(true) }
    }

    override fun close() {
        cancel()
        lock.withLock { releaseLocked() }
    }

    private fun releaseLocked() {
        loaded?.close()
        loaded = null
    }

    private companion object {
        const val HIDDEN = 1024
        const val STATE = 640
    }
}
