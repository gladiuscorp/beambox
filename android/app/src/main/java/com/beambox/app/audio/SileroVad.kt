package com.beambox.app.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.Arrays
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Neural voice activity detector using Silero VAD v5 (16 kHz, 512-sample frames).
 *
 * Used in two places:
 * 1. Streaming during [Recorder.record] so pause splits and silence-stop react to
 *    real speech rather than broadband room noise or desk bumps.
 * 2. Trimming excessive leading/trailing silence (and skipping silence-only tails)
 *    before MedASR inference so quiet pauses never get amplified into hallucinations.
 */
class SileroVad private constructor(
    private val environment: OrtEnvironment,
    private val options: OrtSession.SessionOptions,
    private val session: OrtSession,
) : AutoCloseable {

    private val lock = ReentrantLock()
    private val srTensor = OnnxTensor.createTensor(
        environment,
        LongBuffer.wrap(longArrayOf(16_000L)),
        longArrayOf(),
    )

    // Reusable direct buffers for the streaming recorder path.
    private val streamInputBytes = ByteBuffer.allocateDirect((CONTEXT_SAMPLES + FRAME_SAMPLES) * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val streamInputBuf = streamInputBytes.asFloatBuffer()
    private val streamStateBytes = ByteBuffer.allocateDirect(STATE_SIZE * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val streamStateBuf = streamStateBytes.asFloatBuffer()

    private val streamContext = FloatArray(CONTEXT_SAMPLES)
    private val streamState = FloatArray(STATE_SIZE)
    private val pending = FloatArray(FRAME_SAMPLES)
    private var pendingCount = 0
    private var hangoverFrames = 0

    @Volatile private var closed = false

    /** Resets streaming RNN state at the start of a new recording. */
    fun resetStream() = lock.withLock {
        Arrays.fill(streamContext, 0f)
        Arrays.fill(streamState, 0f)
        pendingCount = 0
        hangoverFrames = 0
    }

    /**
     * Feeds a captured 16 kHz mono chunk into the streaming VAD and returns true
     * if speech was detected in any 32 ms frame (including a short hangover so
     * soft word endings are not clipped).
     */
    fun isSpeech(chunk: FloatArray): Boolean = lock.withLock {
        if (closed) return@withLock false
        var detected = hangoverFrames > 0
        var offset = 0
        while (offset < chunk.size) {
            val take = minOf(FRAME_SAMPLES - pendingCount, chunk.size - offset)
            System.arraycopy(chunk, offset, pending, pendingCount, take)
            pendingCount += take
            offset += take
            if (pendingCount == FRAME_SAMPLES) {
                val prob = runFrameLocked(pending, streamContext, streamState, streamInputBuf, streamStateBuf)
                System.arraycopy(pending, FRAME_SAMPLES - CONTEXT_SAMPLES, streamContext, 0, CONTEXT_SAMPLES)
                pendingCount = 0
                if (prob >= STREAM_THRESHOLD) {
                    hangoverFrames = HANGOVER_FRAMES
                    detected = true
                } else if (hangoverFrames > 0) {
                    hangoverFrames--
                    detected = true
                }
            }
        }
        detected
    }

    /**
     * Scans [pcm] with a fresh VAD state and returns the slice covering all detected
     * speech plus [marginSamples] on each side, or `null` if no speech is present.
     */
    fun trimSilence(pcm: FloatArray, marginSamples: Int = TRIM_MARGIN_SAMPLES): FloatArray? = lock.withLock {
        if (closed || pcm.size < FRAME_SAMPLES) return@withLock pcm
        val frameCount = pcm.size / FRAME_SAMPLES
        val context = FloatArray(CONTEXT_SAMPLES)
        val state = FloatArray(STATE_SIZE)
        val frame = FloatArray(FRAME_SAMPLES)
        val inBuf = ByteBuffer.allocateDirect((CONTEXT_SAMPLES + FRAME_SAMPLES) * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val stBuf = ByteBuffer.allocateDirect(STATE_SIZE * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        val probs = FloatArray(frameCount)
        for (f in 0 until frameCount) {
            System.arraycopy(pcm, f * FRAME_SAMPLES, frame, 0, FRAME_SAMPLES)
            probs[f] = runFrameLocked(frame, context, state, inBuf, stBuf)
            System.arraycopy(frame, FRAME_SAMPLES - CONTEXT_SAMPLES, context, 0, CONTEXT_SAMPLES)
        }
        val range = speechRange(probs, TRIM_THRESHOLD, FRAME_SAMPLES, marginSamples, pcm.size)
            ?: return@withLock null
        if (range.first == 0 && range.last == pcm.size) pcm else pcm.copyOfRange(range.first, range.last)
    }

    private fun runFrameLocked(
        frame: FloatArray,
        context: FloatArray,
        state: FloatArray,
        inBuf: java.nio.FloatBuffer,
        stBuf: java.nio.FloatBuffer,
    ): Float {
        inBuf.clear()
        inBuf.put(context)
        inBuf.put(frame)
        inBuf.flip()

        stBuf.clear()
        stBuf.put(state)
        stBuf.flip()

        OnnxTensor.createTensor(environment, inBuf, INPUT_SHAPE).use { inputTensor ->
            OnnxTensor.createTensor(environment, stBuf, STATE_SHAPE).use { stateTensor ->
                session.run(
                    mapOf(
                        "input" to inputTensor,
                        "state" to stateTensor,
                        "sr" to srTensor,
                    ),
                ).use { result ->
                    val prob = (result.get("output").get() as OnnxTensor).floatBuffer.get(0)
                    val nextState = (result.get("stateN").get() as OnnxTensor).floatBuffer
                    nextState.get(state)
                    return prob
                }
            }
        }
    }

    override fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        srTensor.close()
        session.close()
        options.close()
    }

    companion object {
        const val ASSET = "silero_vad.onnx"
        const val FRAME_SAMPLES = 512
        private const val CONTEXT_SAMPLES = 64
        private const val STATE_SIZE = 2 * 1 * 128
        private val INPUT_SHAPE = longArrayOf(1, (CONTEXT_SAMPLES + FRAME_SAMPLES).toLong())
        private val STATE_SHAPE = longArrayOf(2, 1, 128)

        /** Streaming threshold balances catching soft onsets against rejecting noise. */
        private const val STREAM_THRESHOLD = 0.45f
        /** 5 frames × 32 ms = 160 ms hangover after speech drops below threshold. */
        private const val HANGOVER_FRAMES = 5
        /** Slightly lower threshold for offline trimming so whispered syllables stay intact. */
        private const val TRIM_THRESHOLD = 0.35f
        /** 160 ms margin on each side of detected speech when trimming. */
        const val TRIM_MARGIN_SAMPLES = 2_560

        fun fromAssets(context: Context): SileroVad {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                addConfigEntry("session.intra_op.allow_spinning", "0")
            }
            try {
                val modelBytes = context.assets.open(ASSET).use { it.readBytes() }
                val session = env.createSession(modelBytes, opts)
                return SileroVad(env, opts, session)
            } catch (error: Throwable) {
                opts.close()
                throw error
            }
        }

        /**
         * Pure helper computing `[startSample, endSample)` from per-frame speech probabilities,
         * or `null` if no frame reaches [threshold].
         */
        internal fun speechRange(
            probs: FloatArray,
            threshold: Float,
            frameSamples: Int,
            marginSamples: Int,
            totalSamples: Int,
        ): IntRange? {
            var first = -1
            var last = -1
            for (i in probs.indices) {
                if (probs[i] >= threshold) {
                    if (first < 0) first = i
                    last = i
                }
            }
            if (first < 0) return null
            val start = (first * frameSamples - marginSamples).coerceAtLeast(0)
            val end = ((last + 1) * frameSamples + marginSamples).coerceAtMost(totalSamples)
            return start..end
        }
    }
}
