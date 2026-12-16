package com.beambox.app.asr

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Final-pass, fully local Google MedASR inference through ONNX Runtime. */
class MedAsrTranscriber(private val context: Context) : AutoCloseable {
    private data class Loaded(
        val path: String,
        val session: OrtSession,
        val options: OrtSession.SessionOptions,
        val tokenizer: MedAsrTokenizer,
        val search: MedAsrBeamSearch?,
        val repair: MedAsrWordRepair?,
    )

    private val environment = OrtEnvironment.getEnvironment()
    private val lock = ReentrantLock()
    private var loaded: Loaded? = null
    private val activeRun = AtomicReference<OrtSession.RunOptions?>(null)

    val isLoaded: Boolean get() = loaded != null

    suspend fun load(modelFile: File, threads: Int): Result<Unit> = withContext(Dispatchers.Default) {
        lock.withLock {
            if (loaded?.path == modelFile.absolutePath) return@withLock Result.success(Unit)
            releaseLocked()
            runCatching {
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                }
                try {
                    val tokenizer = MedAsrTokenizer.fromAssets(context)
                    // Both assets only ever improve a transcript, so a build
                    // without them still dictates, with plainer decoding.
                    val lexicon = runCatching { MedAsrLexicon.fromAssets(context) }
                        .onFailure { Log.w("beambox-medasr", "No lexicon", it) }
                        .getOrNull()
                    val languageModel = runCatching { MedAsrLanguageModel.fromAssets(context) }
                        .onFailure { Log.w("beambox-medasr", "No language model; beam search is off", it) }
                        .getOrNull()
                    loaded = Loaded(
                        path = modelFile.absolutePath,
                        session = environment.createSession(modelFile.absolutePath, options),
                        options = options,
                        tokenizer = tokenizer,
                        search = languageModel?.let { MedAsrBeamSearch(tokenizer, it, lexicon) },
                        repair = lexicon?.let { MedAsrWordRepair(tokenizer, it) },
                    )
                } catch (error: Throwable) {
                    options.close()
                    throw error
                }
            }
        }
    }

    data class TranscriptChunk(
        val text: String,
        val endLmState: Long = 0L,
        val speechLevel: Double = 0.0,
    )

    suspend fun transcribe(
        pcm: FloatArray,
        hotwords: Set<String> = emptySet(),
    ): Result<String> = transcribeChunk(pcm, hotwords, initialLmState = 0L, isFinalSegment = true)
        .map { it.text }

    suspend fun transcribeChunk(
        pcm: FloatArray,
        hotwords: Set<String> = emptySet(),
        initialLmState: Long = 0L,
        isFinalSegment: Boolean = true,
        referenceSpeechLevel: Double = 0.0,
    ): Result<TranscriptChunk> = withContext(Dispatchers.Default) {
        lock.withLock {
            val model = loaded
                ?: return@withLock Result.failure(IllegalStateException("No MedASR model loaded"))
            runCatching {
                val startedAt = SystemClock.elapsedRealtime()
                val normalized = MedAsrLevel.normalizeWithLevel(pcm, referenceSpeechLevel)
                val padded = padSilenceEdges(normalized.pcm)
                val features = MedAsrFeatureExtractor.extract(padded)
                val featuresReadyAt = SystemClock.elapsedRealtime()
                val featureBytes = ByteBuffer.allocateDirect(features.values.size * Float.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())
                val featureBuffer = featureBytes.asFloatBuffer().apply {
                    put(features.values)
                    rewind()
                }
                val maskBuffer = ByteBuffer.allocateDirect(features.frameCount)
                    .order(ByteOrder.nativeOrder()).apply {
                        repeat(features.frameCount) { put(1) }
                        rewind()
                    }

                OnnxTensor.createTensor(
                    environment,
                    featureBuffer,
                    longArrayOf(1, features.frameCount.toLong(), MedAsrFeatureExtractor.MEL_BINS.toLong()),
                ).use { featureTensor ->
                    OnnxTensor.createTensor(
                        environment,
                        maskBuffer,
                        longArrayOf(1, features.frameCount.toLong()),
                        OnnxJavaType.BOOL,
                    ).use { maskTensor ->
                        OrtSession.RunOptions().use { runOptions ->
                            activeRun.set(runOptions)
                            try {
                                model.session.run(
                                    mapOf(
                                        "input_features" to featureTensor,
                                        "attention_mask" to maskTensor,
                                    ),
                                    runOptions,
                                ).use { result ->
                                    val decoded = decode(model, result, hotwords, initialLmState, isFinalSegment)
                                    val cleanText = MedAsrTokenizer.withoutNotes(decoded.text)
                                    Log.d(
                                        "beambox-perf",
                                        "MedASR internals: features=" +
                                            "${featuresReadyAt - startedAt}ms, " +
                                            "ORT+decode=${SystemClock.elapsedRealtime() - featuresReadyAt}ms, " +
                                            "frames=${features.frameCount}, chars=${cleanText.length}",
                                    )
                                    TranscriptChunk(cleanText, decoded.endLmState, normalized.speechLevel)
                                }
                            } finally {
                                activeRun.compareAndSet(runOptions, null)
                            }
                        }
                    }
                }
            }
        }
    }

    fun cancel() {
        runCatching { activeRun.get()?.setTerminate(true) }
    }

    /**
     * The current graph reports the best few pieces per frame, which lets the
     * beam search weigh runner-up spellings against the language model, or,
     * without that asset, lets the repair reconsider one word at a time. Older
     * graphs that were already installed report one piece per frame, or raw
     * logits; both still decode greedily.
     */
    private fun decode(
        model: Loaded,
        result: OrtSession.Result,
        hotwords: Set<String>,
        initialLmState: Long,
        isFinalSegment: Boolean,
    ): TranscriptChunk {
        val topIds = result.get(TOP_K_IDS).orElse(null) as? OnnxTensor
        val topScores = result.get(TOP_K_SCORES).orElse(null) as? OnnxTensor
        if (topIds != null && topScores != null) {
            val alternatives = alternativesOf(topIds, topScores)
            val search = model.search
            if (search != null) {
                val decoded = search.decodeWithState(alternatives, hotwords, initialLmState, isFinalSegment)
                return TranscriptChunk(decoded.text, decoded.endState)
            }
            val text = model.repair?.decode(alternatives)
                ?: model.tokenizer.decode(alternatives.bestIds())
            return TranscriptChunk(text)
        }

        val output = result[0] as OnnxTensor
        val shape = (output.info as TensorInfo).shape
        check(shape[0] == 1L) { "Unexpected MedASR output shape ${shape.contentToString()}" }
        val ids = when (shape.size) {
            2 -> {
                val tokens = checkNotNull(output.longBuffer) {
                    "MedASR token output was not int64"
                }
                IntArray(shape[1].toInt()) { frame -> tokens.get(frame).toInt() }
            }
            3 -> argMaxLogits(output, shape)
            else -> error("Unexpected MedASR output shape ${shape.contentToString()}")
        }
        return TranscriptChunk(model.tokenizer.decode(ids))
    }

    private fun alternativesOf(ids: OnnxTensor, scores: OnnxTensor): MedAsrAlternatives {
        val shape = (ids.info as TensorInfo).shape
        check(shape.size == 3 && shape[0] == 1L) {
            "Unexpected MedASR top-k shape ${shape.contentToString()}"
        }
        val frames = shape[1].toInt()
        val perFrame = shape[2].toInt()
        val idBuffer = checkNotNull(ids.longBuffer) { "MedASR top-k ids were not int64" }
        val scoreBuffer = checkNotNull(scores.floatBuffer) { "MedASR top-k scores were not float32" }
        return MedAsrAlternatives(
            ids = IntArray(frames * perFrame) { idBuffer.get(it).toInt() },
            logProbs = FloatArray(frames * perFrame) { scoreBuffer.get(it) },
            frames = frames,
            perFrame = perFrame,
        )
    }

    private fun argMaxLogits(output: OnnxTensor, shape: LongArray): IntArray {
        val frames = shape[1].toInt()
        val vocabulary = shape[2].toInt()
        val logits = checkNotNull(output.floatBuffer) { "MedASR output was not float32" }
        return IntArray(frames) { frame ->
            val offset = frame * vocabulary
            var bestId = 0
            var best = logits.get(offset)
            for (id in 1 until vocabulary) {
                val score = logits.get(offset + id)
                if (score > best) {
                    best = score
                    bestId = id
                }
            }
            bestId
        }
    }

    override fun close() {
        cancel()
        lock.withLock { releaseLocked() }
    }

    private fun releaseLocked() {
        loaded?.session?.close()
        loaded?.options?.close()
        loaded = null
    }

    private companion object {
        /** Named by tools/add_medasr_topk.py when it rewrites the graph's tail. */
        const val TOP_K_IDS = "topk_ids"
        const val TOP_K_SCORES = "topk_logprobs"
        /** 160 ms silence margin on each side so Conformer subsampling never clips edge phonemes. */
        const val EDGE_PAD_SAMPLES = 2_560

        fun padSilenceEdges(pcm: FloatArray): FloatArray {
            if (pcm.isEmpty()) return pcm
            val padded = FloatArray(pcm.size + 2 * EDGE_PAD_SAMPLES)
            pcm.copyInto(padded, EDGE_PAD_SAMPLES)
            return padded
        }
    }
}
