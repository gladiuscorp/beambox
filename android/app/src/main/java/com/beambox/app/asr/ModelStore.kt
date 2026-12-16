package com.beambox.app.asr

import android.content.Context
import android.os.storage.StorageManager
import com.beambox.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class AsrEngine { WHISPER, MEDASR, PARAKEET }

/** A file a model needs beside its main weights, verified the same way. */
data class CompanionFile(
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    /** The name upstream; local names carry a model prefix so versions can coexist. */
    val upstreamName: String = fileName,
)

/**
 * Whisper GGML weights, downloaded on first use rather than bundled — `medium`
 * alone is larger than the Play Store APK limit.
 */
enum class WhisperModel(
    val id: String,
    val label: String,
    val fileName: String,
    val approxBytes: Long,
    val sha256: String,
    val blurb: String,
    val supportsLive: Boolean,
    val supportsFinal: Boolean,
    val englishOnly: Boolean = false,
    val engine: AsrEngine = AsrEngine.WHISPER,
    val includedInLocalBuild: Boolean = false,
    /** Downloaded alongside [fileName]; a model is present only when all of them are. */
    val companions: List<CompanionFile> = emptyList(),
    val upstreamName: String = fileName,
) {
    /**
     * The encoder is a fixed cost per 30s window, so a live pass costs the same
     * for 1s of speech as for 15s. Only a genuinely small model can keep up —
     * hence a separate, cheaper model for the preview than for the final text.
     */
    TINY(
        id = "tiny",
        label = "Tiny",
        fileName = "ggml-tiny-q5_1.bin",
        approxBytes = 32_152_673,
        sha256 = "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7",
        blurb = "32 MB · multilingual · fastest preview · rough",
        supportsLive = true,
        supportsFinal = false,
    ),
    BASE(
        id = "base",
        label = "Base Multilingual",
        fileName = "ggml-base-q5_1.bin",
        approxBytes = 59_707_625,
        sha256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
        blurb = "60 MB · quick preview · works in every listed language",
        supportsLive = true,
        supportsFinal = false,
    ),
    BASE_EN(
        id = "base_en",
        label = "Base English",
        fileName = "ggml-base.en-q5_1.bin",
        approxBytes = 59_721_011,
        sha256 = "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f",
        blurb = "60 MB · recommended English preview · clearer than multilingual Base",
        supportsLive = true,
        supportsFinal = false,
        englishOnly = true,
    ),
    SMALL(
        id = "small",
        label = "Small Multilingual",
        fileName = "ggml-small-q5_1.bin",
        approxBytes = 190_085_487,
        sha256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
        blurb = "190 MB · accurate final text · optional slower live preview",
        supportsLive = true,
        supportsFinal = true,
    ),
    SMALL_EN(
        id = "small_en",
        label = "Small English",
        fileName = "ggml-small.en-q5_1.bin",
        approxBytes = 190_098_681,
        sha256 = "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30",
        blurb = "190 MB · recommended for accurate English · optional live preview",
        supportsLive = true,
        supportsFinal = true,
        englishOnly = true,
    ),
    MEDIUM(
        id = "medium",
        label = "Medium Multilingual",
        fileName = "ggml-medium-q5_0.bin",
        approxBytes = 539_212_467,
        sha256 = "19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f",
        blurb = "539 MB · slower · strong multilingual accuracy",
        supportsLive = false,
        supportsFinal = true,
    ),
    LARGE_V3_TURBO(
        id = "large_v3_turbo",
        label = "Large v3 Turbo",
        fileName = "ggml-large-v3-turbo-q5_0.bin",
        approxBytes = 574_041_195,
        sha256 = "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2",
        blurb = "574 MB · strongest option · multilingual · high-end phones",
        supportsLive = false,
        supportsFinal = true,
    ),
    MEDASR(
        id = "medasr",
        label = "Google MedASR",
        fileName = "medasr-int8-topk.onnx",
        approxBytes = 113_995_568,
        sha256 = "5ae7199b99e7828e8974a0af84c6308f9d9194ff154317afcaeea07fda1f4dc5",
        blurb = "128 MB · English medical vocabulary · final transcript only · review every transcript",
        supportsLive = false,
        supportsFinal = true,
        englishOnly = true,
        engine = AsrEngine.MEDASR,
        includedInLocalBuild = true,
        // Never bundled; downloaded from MODEL_BASE_URL in
        // the store edition, under the HAI-DEF terms the user accepts first.
        companions = listOf(
            CompanionFile(
                fileName = "medasr-lexicon.bin",
                bytes = 3_812_667,
                sha256 = "3dd087c471f4a0346399ad6f3e35c807c8d8ab7c4a53200b16ee4a4179d64f88",
            ),
            CompanionFile(
                fileName = "medasr-lm.bin",
                bytes = 10_011_924,
                sha256 = "b4e8c72c42b7c9852c2a43873de080fa1c883a67d5c37f7a2e7b42fb30368a1b",
            ),
            CompanionFile(
                fileName = "medasr-tokenizer.json",
                bytes = 51_454,
                sha256 = "6d74a85891527e9427cc68f27dfa4b4a90b279ff565aeddf58e90ec88246d84a",
            ),
        ),
    ),
    /**
     * NVIDIA's FastConformer-TDT, run through the same ONNX Runtime as MedASR.
     * The NeMo mel frontend ships as its own tiny graph, so features match
     * training exactly. Writes its own punctuation and capitals.
     */
    PARAKEET_TDT_V2(
        id = "parakeet_tdt_v2",
        label = "NVIDIA Parakeet TDT v2",
        fileName = "parakeet-tdt-0.6b-v2-encoder.int8.onnx",
        approxBytes = 652_184_014,
        sha256 = "3e0581fda6ab843888b51e56d7ee78b6d5bc3237ec113af1f732d1d5286aa155",
        blurb = "661 MB · English · punctuated · fast for its accuracy · high-end phones",
        supportsLive = false,
        supportsFinal = true,
        englishOnly = true,
        engine = AsrEngine.PARAKEET,
        upstreamName = "encoder-model.int8.onnx",
        companions = listOf(
            CompanionFile(
                fileName = "parakeet-tdt-0.6b-v2-decoder_joint.int8.onnx",
                bytes = 8_998_286,
                sha256 = "a449f49acd68979d418651dd2dcb737cc0f1bf0225e009e29ee326354edbf7d3",
                upstreamName = "decoder_joint-model.int8.onnx",
            ),
            CompanionFile(
                fileName = "parakeet-tdt-0.6b-v2-nemo128.onnx",
                bytes = 139_764,
                sha256 = "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f",
                upstreamName = "nemo128.onnx",
            ),
            CompanionFile(
                fileName = "parakeet-tdt-0.6b-v2-vocab.txt",
                bytes = 9_384,
                sha256 = "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d",
                upstreamName = "vocab.txt",
            ),
        ),
    );

    /** Everything a download fetches, for progress, storage checks and labels. */
    val totalBytes: Long get() = approxBytes + companions.sumOf { it.bytes }

    /** Every file the model needs, main weights first. */
    val files: List<CompanionFile>
        get() = listOf(CompanionFile(fileName, approxBytes, sha256, upstreamName)) + companions

    /** Whether this build knows a server to download the model from. */
    val downloadable: Boolean
        get() = engine != AsrEngine.MEDASR || BuildConfig.MODEL_BASE_URL.isNotBlank()

    /**
     * Where [upstream] (the weights' or a companion's upstream name) is downloaded
     * from: the developer's own server when the build names one, otherwise the
     * pinned Hugging Face revision. Every file is SHA-256 checked either way.
     */
    fun urlFor(upstream: String): String {
        val base = BuildConfig.MODEL_BASE_URL.trimEnd('/')
        if (base.isNotEmpty()) {
            val folder = when (engine) {
                AsrEngine.WHISPER -> "whisper"
                AsrEngine.PARAKEET -> "parakeet"
                AsrEngine.MEDASR -> "medasr"
            }
            return "$base/$folder/$upstream"
        }
        return when (engine) {
            AsrEngine.WHISPER ->
                "https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/$upstream"
            AsrEngine.PARAKEET ->
                "https://huggingface.co/istupakov/parakeet-tdt-0.6b-v2-onnx/resolve/$PARAKEET_REVISION/$upstream"
            AsrEngine.MEDASR -> error("$label has no download server in this build")
        }
    }

    fun supportsLanguage(language: String): Boolean = !englishOnly || language == "en"

    companion object {
        // Keep the artifact URL and checksums reproducible if the upstream repo changes.
        private const val MODEL_REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"
        private const val PARAKEET_REVISION = "0bbb45a3365852604aef28b538a8f066f4ccaa85"
    }
}

sealed interface DownloadState {
    data object Absent : DownloadState
    data class Downloading(val bytes: Long, val total: Long) : DownloadState {
        val progress: Float get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f
    }
    data object Present : DownloadState
    data class Failed(val message: String) : DownloadState
}

class ModelStore(private val context: Context) {

    private val dir: File get() = File(context.filesDir, "models").apply { mkdirs() }

    fun fileFor(model: WhisperModel) = File(dir, model.fileName)

    fun isPresent(model: WhisperModel): Boolean {
        val f = fileFor(model)
        // A partial or replaced download must never reach the native model parser.
        return f.exists() && f.length() == model.approxBytes &&
            model.companions.all { File(dir, it.fileName).length() == it.bytes } &&
            when (model.engine) {
                AsrEngine.WHISPER -> hasGgmlHeader(f)
                // Downloads and the bundled copy are SHA-256 checked before the
                // rename that makes them visible here.
                AsrEngine.MEDASR, AsrEngine.PARAKEET -> true
            }
    }

    /** The app-private copy of one of [model]'s companion files. */
    fun companionFor(model: WhisperModel, fileName: String): File {
        require(model.companions.any { it.fileName == fileName }) { "$fileName is not part of ${model.label}" }
        return File(dir, fileName)
    }

    /** Whether this APK carries the MedASR files (never, in this build). */
    val hasBundledMedAsr: Boolean by lazy {
        runCatching { context.assets.list("")?.contains(BUNDLED_MEDASR_ASSET) == true }
            .getOrDefault(false)
    }

    /**
     * Installs the gated, locally exported MedASR assets into app-private storage.
     * The Hugging Face token is deliberately never stored in or sent by the app.
     */
    suspend fun installBundledMedAsr(): Result<File> = withContext(Dispatchers.IO) {
        val model = WhisperModel.MEDASR
        val target = fileFor(model)
        if (isPresent(model)) return@withContext Result.success(target)

        runCatching {
            check(hasBundledMedAsr) { "MedASR is not bundled in this build" }
            for (file in model.files) {
                if (File(dir, file.fileName).length() != file.bytes) copyBundled(file)
            }
            // Earlier versions stored the full-logits graph, then the one-token
            // -per-frame graph, under their own names. Neither is selected now,
            // so reclaim their 107 MB each once this graph is verified.
            LEGACY_MEDASR_FILES.forEach { File(dir, it).delete() }
            target
        }
    }

    /** Copies one bundled asset to a `.part`, checks it, then renames it into place. */
    private fun copyBundled(file: CompanionFile) {
        val target = File(dir, file.fileName)
        val part = File(dir, file.fileName + ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            context.assets.open(file.fileName).use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        copied += count
                    }
                }
            }
            check(copied == file.bytes) {
                "Bundled ${file.fileName} is $copied bytes; expected ${file.bytes}"
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            check(actualSha == file.sha256) { "Bundled ${file.fileName} checksum failed" }
            if (target.exists()) check(target.delete()) { "could not replace ${file.fileName}" }
            check(part.renameTo(target)) { "could not install ${file.fileName}" }
        } catch (error: Throwable) {
            part.delete()
            throw error
        }
    }

    /** What [importFiles] did with the files the user picked. */
    data class ImportReport(
        /** Models that are now complete and usable. */
        val completed: List<WhisperModel>,
        /** Models with some files imported but others still missing (by file name). */
        val incomplete: Map<WhisperModel, List<String>>,
        /** Picked files that match no known model file. */
        val unrecognised: List<String>,
    )

    /**
     * Installs model files the user picked (e.g. from Downloads), whatever they
     * are named: each is copied to a `.part`, identified by its SHA-256 against
     * every file this app knows, and only then renamed into place. A file that
     * matches nothing is discarded, so nothing unverified reaches a native parser.
     */
    suspend fun importFiles(sources: List<Pair<String, () -> java.io.InputStream?>>): ImportReport =
        withContext(Dispatchers.IO) { importModelFiles(dir, sources) { isPresent(it) } }

    private fun hasGgmlHeader(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == magic.size &&
                magic.contentEquals(byteArrayOf(0x6C, 0x6D, 0x67, 0x67))
        }
    }.getOrDefault(false)

    fun delete(model: WhisperModel): Boolean =
        model.files.map { File(dir, it.fileName).delete() }.first()

    /**
     * Downloads to a `.part` file and renames on success, so an interrupted
     * transfer can never be mistaken for a usable model.
     */
    suspend fun download(
        model: WhisperModel,
        onProgress: (bytes: Long, total: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        check(model.downloadable) { "${model.label} has no download server in this build" }
        val target = fileFor(model)
        if (isPresent(model)) return@withContext Result.success(target)

        runCatching {
            val missing = model.files.filter { File(dir, it.fileName).length() != it.bytes }
            val reserve = 64L * 1024 * 1024
            val needed = missing.sumOf { it.bytes }
            val available = runCatching {
                val storage = context.getSystemService(StorageManager::class.java)
                storage.getAllocatableBytes(storage.getUuidForPath(dir))
            }.getOrNull()
            if (available != null) {
                check(available >= needed + reserve) {
                    "Not enough storage for ${model.label}; free at least " +
                        "${(needed + reserve) / 1_000_000} MB"
                }
            }
            // Files a previous attempt finished count as done; their size was
            // only reached after the checksum passed and the rename succeeded.
            var done = model.totalBytes - needed
            // Small files first, so an interrupted large transfer leaves them in place.
            for (file in missing.sortedBy { it.bytes }) {
                val base = done
                fetch(model, file) { got -> onProgress(base + got, model.totalBytes) }
                done += file.bytes
            }
            target
        }
    }

    /** Downloads one file to a `.part` and renames it only once its checksum passes. */
    private fun fetch(model: WhisperModel, file: CompanionFile, onProgress: (Long) -> Unit) {
        val target = File(dir, file.fileName)
        val part = File(dir, file.fileName + ".part")
        try {
            var url = URL(model.urlFor(file.upstreamName))
            fun open(u: URL): HttpURLConnection = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
            }
            var conn = open(url)
            var redirects = 0
            try {
                // Hosts often serve weights via a CDN redirect. Refuse a
                // downgrade because model files are parsed by native code.
                while (conn.responseCode in 300..399 && redirects++ < 5) {
                    val location = checkNotNull(conn.getHeaderField("Location")) {
                        "Redirect missing Location"
                    }
                    url = URL(url, location)
                    check(url.protocol == "https") { "Refusing non-HTTPS model redirect" }
                    conn.disconnect()
                    conn = open(url)
                }
                check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }

                val expected = conn.contentLengthLong.takeIf { it > 0 }
                var read = 0L
                val digest = MessageDigest.getInstance("SHA-256")
                conn.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            read += n
                            onProgress(read)
                        }
                    }
                }
                if (expected != null) check(read == expected) {
                    "Incomplete download ($read of $expected bytes)"
                }
                check(read == file.bytes) {
                    "Unexpected size for ${file.upstreamName} ($read of ${file.bytes} bytes)"
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualSha == file.sha256) { "Model checksum failed; please retry the download" }
            } finally {
                conn.disconnect()
            }
            if (model.engine == AsrEngine.WHISPER) {
                check(hasGgmlHeader(part)) { "Downloaded file is not a Whisper GGML model" }
            }
            if (target.exists()) check(target.delete()) { "could not replace corrupt model" }
            check(part.renameTo(target)) { "could not finalise download" }
        } catch (error: Throwable) {
            part.delete()
            throw error
        }
    }

    companion object {
        private const val BUNDLED_MEDASR_ASSET = "medasr-int8-topk.onnx"
        private val LEGACY_MEDASR_FILES =
            listOf("medasr-int8.onnx", "medasr-int8-token-ids.onnx")
    }
}

/** The core of [ModelStore.importFiles], separate so tests can run it on a temp folder. */
internal fun importModelFiles(
    dir: File,
    sources: List<Pair<String, () -> java.io.InputStream?>>,
    isPresent: (WhisperModel) -> Boolean,
): ModelStore.ImportReport {
    val known = WhisperModel.entries.flatMap { m -> m.files.map { it to m } }
    val bySha = known.associateBy { it.first.sha256 }
    val touched = linkedSetOf<WhisperModel>()
    val unrecognised = mutableListOf<String>()
    for ((name, open) in sources) {
        val part = File(dir, "import-${System.nanoTime()}.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            val input = open()
            if (input == null) {
                unrecognised += name
                continue
            }
            input.use { inp ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = inp.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        copied += n
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val match = bySha[sha]
            if (match == null || match.first.bytes != copied) {
                unrecognised += name
                continue
            }
            val (file, model) = match
            val target = File(dir, file.fileName)
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "could not install ${file.fileName}" }
            touched += model
        } finally {
            part.delete()
        }
    }
    val completed = touched.filter { isPresent(it) }
    val incomplete = (touched - completed.toSet()).associateWith { m ->
        m.files.filter { File(dir, it.fileName).length() != it.bytes }.map { it.fileName }
    }
    return ModelStore.ImportReport(completed, incomplete, unrecognised)
}
