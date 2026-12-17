package com.beambox.app.ui

import android.provider.OpenableColumns
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import com.beambox.app.BuildConfig
import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.beambox.app.asr.DownloadState
import com.beambox.app.asr.AsrEngine
import com.beambox.app.asr.MedAsrBeamSearch
import com.beambox.app.asr.MedAsrTranscriber
import com.beambox.app.asr.ParakeetTranscriber
import com.beambox.app.asr.MedAsrSegmentAccumulator
import com.beambox.app.asr.ModelDownloader
import com.beambox.app.asr.ModelStore
import com.beambox.app.asr.SpokenPunctuation
import com.beambox.app.asr.Transcriber
import com.beambox.app.asr.WhisperModel
import com.beambox.app.audio.Recorder
import com.beambox.app.audio.SileroVad
import com.beambox.app.ble.BeamboxLink
import com.beambox.app.ble.BridgeOperationException
import com.beambox.app.ble.Discovered
import com.beambox.app.ble.HostLayout
import com.beambox.app.ble.HostOs
import com.beambox.app.ble.HostState
import com.beambox.app.ble.LinkState
import com.beambox.app.ble.OutputTarget
import com.beambox.app.ble.Proto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

enum class Phase { IDLE, RECORDING, TRANSCRIBING, COUNTDOWN, SENDING }

sealed interface OtaState {
    data object Idle : OtaState
    data class Updating(val progress: Float) : OtaState
    data object Rebooting : OtaState
    data object Done : OtaState
    data class Failed(val message: String) : OtaState
}

data class UiState(
    val phase: Phase = Phase.IDLE,
    /** Committed text. Editable by the user. */
    val transcript: String = "",
    /** Provisional text from the live pass; replaced by the final pass. */
    val partial: String = "",
    val level: Float = 0f,
    val elapsedMs: Long = 0,
    val statusLine: String = "",
    val error: String? = null,
    val modelReady: Boolean = false,
    val download: DownloadState = DownloadState.Absent,
    /** Per-model download state, keyed by model id. */
    val downloads: Map<String, DownloadState> = emptyMap(),
    val countdown: Int = 0,
    /**
     * How many leading characters of [transcript] have been typed on the host.
     * The transcript mirrors the computer's text box, so the two stay aligned
     * and a later send only transmits what is new.
     */
    val typedChars: Int = 0,
    val livePreviewPaused: Boolean = false,
    /** Streaming is on but its model has not been downloaded yet. */
    val liveModelMissing: Boolean = false,
    /** Fixes just learned from the user's edits, announced once with an Undo. */
    val learned: List<Correction> = emptyList(),
    /** One-off message, e.g. the result of importing model files. */
    val notice: String? = null,
    /** MedASR was imported in the store edition before its terms were accepted. */
    val importedMedAsrNeedsTerms: Boolean = false,
    /** Waiting for the user to confirm a send (Clinical Safety Mode or untypable text). */
    val confirmSend: SendConfirmation? = null,
)

/** What the confirm dialog shows: where the text goes and what will not survive the trip. */
data class SendConfirmation(
    val destination: String,
    val characters: Int,
    val untypable: Set<String>,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        /** Gap between live passes. Each pass re-reads all audio so far. */
        private const val LIVE_INTERVAL_MS = 350L
        /** Live passes stop past this much audio, to protect battery and thermals. */
        private const val LIVE_MAX_SECONDS = 120f
        private const val MIN_AUDIO_SECONDS = 0.8f
        /** Split only at an established pause, never in the middle of a word. */
        private const val MEDASR_SEGMENT_PAUSE_MS = 900L
        private const val MEDASR_RESUME_MS = 250L
        private const val MEDASR_MIN_SEGMENT_SECONDS = 1.0f
        /** One 25 ms analysis window is the shortest input the frontend accepts. */
        private const val MEDASR_MIN_TAIL_SAMPLES = 400
    }

    private val models = ModelStore(app)
    private val nativeLibraryDir = app.applicationInfo.nativeLibraryDir
    private val transcriber = Transcriber(nativeLibraryDir)
    private val medAsrTranscriber = MedAsrTranscriber(app)
    private val parakeetTranscriber = ParakeetTranscriber()
    // A second context so the preview and the final pass never queue behind
    // each other, and so each can use a model sized for its job.
    private val liveTranscriber = Transcriber(nativeLibraryDir)
    private val sileroVad: SileroVad? = runCatching { SileroVad.fromAssets(app) }
        .onFailure { Log.w("beambox-vad", "Silero VAD unavailable; using energy gate", it) }
        .getOrNull()
    private val recorder = Recorder(sileroVad)
    private val settingsStore = SettingsStore(app)
    private val drafts = DraftStore(app)
    val link = BeamboxLink(app)

    /** A bridge waiting for its passkey; the UI answers through [answerPasskey]. */
    data class PasskeyRequest(
        val deviceName: String,
        val prefill: String,
        val answer: CompletableDeferred<String?>,
    )
    private val _passkeyRequest = MutableStateFlow<PasskeyRequest?>(null)
    val passkeyRequest: StateFlow<PasskeyRequest?> = _passkeyRequest.asStateFlow()

    init {
        link.passkeyProvider = { name ->
            val answer = CompletableDeferred<String?>()
            _passkeyRequest.value = PasskeyRequest(name, "", answer)
            try { answer.await() } finally { _passkeyRequest.value = null }
        }
    }

    fun answerPasskey(passkey: String?) {
        _passkeyRequest.value?.answer?.complete(passkey)
    }

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    val linkState: StateFlow<LinkState> get() = link.state
    val discovered: StateFlow<List<Discovered>> get() = link.found

    private val _otaState = MutableStateFlow<OtaState>(OtaState.Idle)
    val otaState: StateFlow<OtaState> = _otaState.asStateFlow()

    val bundledFirmwareVersion: Int? by lazy {
        runCatching {
            getApplication<Application>().assets
                .open("bridge-firmware-version.txt")
                .bufferedReader().use { it.readText().trim().toIntOrNull() }
        }.getOrNull()
    }

    private var liveJob: Job? = null
    private var liveModelReady = false
    private var sendJob: Job? = null
    @Volatile private var medAsrSegmentBusy = false

    /**
     * The transcript as the model produced it, or as the user last confirmed it.
     * What the user changes from this is what they corrected.
     */
    private var reviewedText = ""

    /**
     * Whether [UiState.typedChars] still describes text this app typed into the
     * window that has focus now. Cleared whenever the bridge disconnects or the
     * app restarts; only then is deleting a word allowed to send backspaces.
     */
    private var mirrorTrusted = false

    init {
        viewModelScope.launch {
            // Bring back whatever was in the box when the app last died, then keep
            // the disk copy current. Restore first so the empty initial state never
            // overwrites the saved draft.
            // A restored draft is unsent text only. What the computer holds now
            // is unknown (another document may have focus), so the mirror starts
            // at zero: nothing is ever erased there on the strength of old state.
            val saved = settingsStore.flow.first()
            if (saved.keepDrafts && !saved.clinicalSafety) {
                drafts.load()?.let { d ->
                    // Older versions saved the whole box plus how much was typed;
                    // only the part after that offset was never sent.
                    val unsent = unsentPart(d.transcript, d.typedChars)
                    if (_ui.value.transcript.isEmpty() && unsent.isNotEmpty()) {
                        reviewedText = unsent
                        _ui.value = _ui.value.copy(transcript = unsent, typedChars = 0)
                    }
                }
            } else {
                drafts.delete()
            }
            combine(_ui, _settings) { ui, st ->
                // Sent text is never kept on disk; only the unsent part after it
                // is. Saving the whole box would bring sent text back as unsent
                // after a restart, and a Send would type it a second time.
                val unsent = unsentPart(ui.transcript, ui.typedChars)
                if (st.keepDrafts && !st.clinicalSafety && TranscriptText.hasContent(unsent)) unsent else ""
            }
                .distinctUntilChanged()
                .collect { text -> if (text.isEmpty()) drafts.delete() else drafts.save(Draft(text, 0)) }
        }
        viewModelScope.launch {
            ModelDownloader.states.collect { map ->
                val current = _settings.value
                _ui.value = _ui.value.copy(
                    download = map[current.model.id]
                        ?: map[current.liveModel.id]
                        ?: DownloadState.Absent,
                    downloads = map,
                )
            }
        }
        viewModelScope.launch {
            // After any disconnect the focused window may have changed: stop
            // treating the app's text as a mirror of it.
            link.state.collect { if (it !is LinkState.Connected) mirrorTrusted = false }
        }
        viewModelScope.launch {
            ModelDownloader.completed.collect { finishedId ->
                if (finishedId == null) return@collect
                val model = WhisperModel.entries.firstOrNull { it.id == finishedId }
                val s = _settings.value
                if (model == s.model) ensureModelLoaded()
                if (model == s.liveModel) ensureLiveModelLoaded()
                ModelDownloader.acknowledgeCompletion()
            }
        }
        viewModelScope.launch {
            // A local developer build may contain the gated model, but never
            // the Hugging Face credential used to obtain it.
            models.installBundledMedAsr().onFailure {
                Log.i("beambox-medasr", "No bundled MedASR asset: ${it.message}")
            }
            settingsStore.migrate()
            settingsStore.flow.collect { s ->
                val modelChanged = s.model != _settings.value.model
                val liveModelChanged = s.liveModel != _settings.value.liveModel
                _settings.value = s
                _ui.value = _ui.value.copy(modelReady = models.isPresent(s.model))
                if (modelChanged || !isFinalModelLoaded(s.model)) ensureModelLoaded()
                if (s.streaming && (liveModelChanged || !liveTranscriber.isLoaded)) {
                    ensureLiveModelLoaded()
                }
            }
        }
    }

    fun updateSettings(block: (Settings) -> Settings) {
        viewModelScope.launch { settingsStore.update(block(_settings.value)) }
    }

    fun setTranscript(text: String) {
        // Hand-editing can shorten the text below what the host already has;
        // the mirror must never claim more is typed than exists.
        _ui.value = _ui.value.copy(
            transcript = text,
            typedChars = _ui.value.typedChars.coerceAtMost(text.length),
        )
    }

    /** Clears the app's text box only. The computer keeps whatever it has. */
    fun clearTranscript() {
        // Correcting the box and then clearing it is how a user teaches the
        // phone after the text was already typed, so the edit still counts.
        learnFromEdits()
        reviewedText = ""
        _ui.value = _ui.value.copy(transcript = "", typedChars = 0, statusLine = "")
    }

    /**
     * Drops the last word from the app's text box, and erases the same
     * characters on the computer for whatever portion had already been typed.
     */
    fun deleteLastWord() {
        val raw = _ui.value.transcript
        if (raw.isEmpty()) return

        val withoutTrailingSpace = raw.trimEnd()
        if (withoutTrailingSpace.isEmpty()) {
            // Nothing but whitespace left; drop it and erase it on the host.
            applyTrim("", raw.length)
            return
        }
        val cut = withoutTrailingSpace.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
        val next = if (cut < 0) "" else withoutTrailingSpace.substring(0, cut)
        applyTrim(next, raw.length - next.length)
    }

    private fun applyTrim(next: String, removed: Int) {
        val typed = _ui.value.typedChars
        // Only the removed characters that had actually reached the host need
        // backspaces; anything dictated but not yet sent exists only locally.
        val eraseOnHost = (typed - next.length).coerceAtLeast(0)
        _ui.value = _ui.value.copy(
            transcript = next,
            typedChars = typed.coerceAtMost(next.length),
        )
        if (eraseOnHost > 0 && (!mirrorTrusted || _settings.value.clinicalSafety)) {
            _ui.value = _ui.value.copy(notice = "Removed in the app only. The computer's text was not changed.")
            return
        }
        if (eraseOnHost > 0 && link.state.value is LinkState.Connected) {
            viewModelScope.launch {
                if (!link.backspace(eraseOnHost)) {
                    _ui.value = _ui.value.copy(error = "Could not erase on the computer")
                }
            }
        }
    }

    fun dismissError() { _ui.value = _ui.value.copy(error = null) }
    fun dismissNotice() { _ui.value = _ui.value.copy(notice = null) }

    // ---- importing model files --------------------------------------------

    /** Installs model files picked from the phone's storage (e.g. Downloads). */
    fun importModels(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val resolver = getApplication<Application>().contentResolver
        val sources = uris.map { uri ->
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: uri.lastPathSegment ?: "file"
            name to { resolver.openInputStream(uri) }
        }
        viewModelScope.launch {
            _ui.value = _ui.value.copy(notice = "Checking ${sources.size} file(s)…")
            val report = runCatching { models.importFiles(sources) }.getOrElse {
                _ui.value = _ui.value.copy(notice = null, error = "Import failed: ${it.message}")
                return@launch
            }
            val parts = buildList {
                report.completed.forEach { add("Installed ${it.label}") }
                report.incomplete.forEach { (m, missing) ->
                    add("${m.label} still needs ${missing.joinToString(", ")}")
                }
                if (report.unrecognised.isNotEmpty()) {
                    add("Not a known model file: ${report.unrecognised.joinToString(", ")}")
                }
            }
            val needsTerms = WhisperModel.MEDASR in report.completed &&
                !BuildConfig.MEDASR && !_settings.value.medAsrTermsAccepted
            _ui.value = _ui.value.copy(
                notice = parts.joinToString(". ").ifEmpty { "Nothing imported" },
                importedMedAsrNeedsTerms = needsTerms,
                modelReady = models.isPresent(_settings.value.model),
                liveModelMissing = !models.isPresent(_settings.value.liveModel),
            )
            if (_settings.value.model in report.completed) ensureModelLoaded()
        }
    }

    /** The store edition's HAI-DEF terms, answered after importing MedASR. */
    fun answerImportedMedAsrTerms(accepted: Boolean) {
        _ui.value = _ui.value.copy(importedMedAsrNeedsTerms = false)
        if (accepted) updateSettings { it.copy(medAsrTermsAccepted = true) }
        else deleteModel(WhisperModel.MEDASR)
    }

    // ---- corrections -------------------------------------------------------

    /** Saves every word the user corrected since the model last wrote or they last confirmed. */
    private fun learnFromEdits() {
        val text = _ui.value.transcript
        // Clinical Safety Mode keeps nothing from dictation on the phone, and a
        // learned rule would hold words (patient names) from it in settings.
        if (_settings.value.clinicalSafety) {
            reviewedText = text
            return
        }
        val fresh = Corrections.learn(reviewedText, text) - _settings.value.corrections.toSet()
        reviewedText = text
        if (fresh.isEmpty()) return
        updateSettings { s -> s.copy(corrections = fresh.fold(s.corrections, Corrections::add)) }
        _ui.value = _ui.value.copy(learned = _ui.value.learned + fresh)
    }

    fun forgetCorrections(rules: List<Correction>) {
        updateSettings { it.copy(corrections = it.corrections - rules.toSet()) }
    }

    fun dismissLearned(rules: List<Correction>) {
        _ui.value = _ui.value.copy(learned = _ui.value.learned - rules.toSet())
    }

    // ---- model -------------------------------------------------------------

    private suspend fun ensureModelLoaded(): Boolean {
        val model = _settings.value.model
        if (!models.isPresent(model)) {
            _ui.value = _ui.value.copy(modelReady = false, download = DownloadState.Absent)
            return false
        }
        _ui.value = _ui.value.copy(statusLine = "Loading ${model.label}…")
        val r = when (model.engine) {
            AsrEngine.WHISPER -> {
                medAsrTranscriber.close()
                parakeetTranscriber.close()
                transcriber.load(models.fileFor(model))
            }
            AsrEngine.MEDASR -> {
                transcriber.close()
                parakeetTranscriber.close()
                medAsrTranscriber.load(models.fileFor(model), fullThreads())
            }
            AsrEngine.PARAKEET -> {
                transcriber.close()
                medAsrTranscriber.close()
                val (joint, frontend, vocab) = model.companions.map { models.companionFor(model, it.fileName) }
                parakeetTranscriber.load(models.fileFor(model), joint, frontend, vocab, fullThreads())
            }
        }
        _ui.value = _ui.value.copy(
            modelReady = r.isSuccess,
            statusLine = "",
            error = r.exceptionOrNull()?.message,
        )
        return r.isSuccess
    }

    private fun isFinalModelLoaded(model: WhisperModel) = when (model.engine) {
        AsrEngine.WHISPER -> transcriber.isLoaded
        AsrEngine.MEDASR -> medAsrTranscriber.isLoaded
        AsrEngine.PARAKEET -> parakeetTranscriber.isLoaded
    }

    /** The ONNX engines take whole pause-delimited segments, not a live window. */
    private suspend fun transcribeSegment(
        engine: AsrEngine,
        pcm: FloatArray,
        initialLmState: Long = 0L,
        isFinalSegment: Boolean = true,
        referenceSpeechLevel: Double = 0.0,
    ): Result<MedAsrTranscriber.TranscriptChunk> = when (engine) {
        AsrEngine.MEDASR -> {
            val trimmed = if (sileroVad != null) {
                withContext(Dispatchers.Default) { sileroVad.trimSilence(pcm) }
                    ?: return Result.success(
                        MedAsrTranscriber.TranscriptChunk("", initialLmState, referenceSpeechLevel),
                    )
            } else {
                pcm
            }
            if (trimmed.size < MEDASR_MIN_TAIL_SAMPLES) {
                Result.success(
                    MedAsrTranscriber.TranscriptChunk("", initialLmState, referenceSpeechLevel),
                )
            } else {
                medAsrTranscriber.transcribeChunk(
                    pcm = trimmed,
                    hotwords = medAsrHotwords(_settings.value),
                    initialLmState = initialLmState,
                    isFinalSegment = isFinalSegment,
                    referenceSpeechLevel = referenceSpeechLevel,
                )
            }
        }
        AsrEngine.PARAKEET -> parakeetTranscriber.transcribe(pcm)
            .map { MedAsrTranscriber.TranscriptChunk(it) }
        AsrEngine.WHISPER -> error("Whisper transcribes the whole recording at once")
    }

    private fun medAsrHotwords(s: Settings): Set<String> {
        if (s.vocabulary.isBlank() && s.corrections.isEmpty()) return emptySet()
        val sources = ArrayList<String>(s.corrections.size + 1)
        if (s.vocabulary.isNotBlank()) sources += s.vocabulary
        for (c in s.corrections) sources += c.meant
        return MedAsrBeamSearch.parseHotwords(*sources.toTypedArray())
    }

    private fun whisperPromptFor(s: Settings): String? {
        val extras = s.corrections.map { it.meant.trim() }.filter { it.isNotEmpty() }.distinct()
        val base = s.vocabulary.trim()
        return when {
            base.isEmpty() && extras.isEmpty() -> null
            extras.isEmpty() -> base
            base.isEmpty() -> extras.joinToString(", ")
            else -> "$base, ${extras.joinToString(", ")}"
        }
    }

    private suspend fun ensureLiveModelLoaded(): Boolean {
        val model = _settings.value.liveModel
        if (!models.isPresent(model)) {
            liveModelReady = false
            _ui.value = _ui.value.copy(liveModelMissing = true)
            return false
        }
        _ui.value = _ui.value.copy(liveModelMissing = false)
        val r = liveTranscriber.load(models.fileFor(model))
        liveModelReady = r.isSuccess
        return liveModelReady
    }

    fun downloadModel(model: WhisperModel) {
        if (model.engine == AsrEngine.MEDASR && models.hasBundledMedAsr) {
            viewModelScope.launch {
                models.installBundledMedAsr().fold(
                    onSuccess = { ensureModelLoaded() },
                    onFailure = { _ui.value = _ui.value.copy(error = it.message) },
                )
            }
        } else {
            ModelDownloader.start(getApplication(), model)
        }
    }

    fun cancelDownload() = ModelDownloader.cancel(getApplication())

    fun downloadStateOf(model: WhisperModel): DownloadState = ModelDownloader.stateOf(model)

    fun deleteModel(model: WhisperModel) {
        viewModelScope.launch {
            models.delete(model)
            if (model == _settings.value.model) {
                when (model.engine) {
                    AsrEngine.MEDASR -> medAsrTranscriber.close()
                    AsrEngine.PARAKEET -> parakeetTranscriber.close()
                    AsrEngine.WHISPER -> transcriber.close()
                }
            }
            if (model == _settings.value.liveModel) {
                liveTranscriber.close()
                liveModelReady = false
            }
            _ui.value = _ui.value.copy(
                modelReady = models.isPresent(_settings.value.model),
                download = DownloadState.Absent,
                liveModelMissing = !models.isPresent(_settings.value.liveModel),
            )
        }
    }

    fun isModelPresent(model: WhisperModel) = models.isPresent(model)

    // ---- dictation ---------------------------------------------------------

    fun toggleRecording() {
        if (_ui.value.phase == Phase.RECORDING) { recorder.stop(); return }
        if (_ui.value.phase != Phase.IDLE) return

        viewModelScope.launch {
            val selectedModel = _settings.value.model
            if (!isFinalModelLoaded(selectedModel) && !ensureModelLoaded()) {
                _ui.value = _ui.value.copy(error = "Install the selected model first")
                return@launch
            }

            _ui.value = _ui.value.copy(
                phase = Phase.RECORDING, elapsedMs = 0, error = null,
                partial = "", livePreviewPaused = false,
                statusLine = "",   // otherwise the previous run's timing lingers
            )
            recorder.silenceStopMs = _settings.value.silenceStopSeconds * 1000L
            // Lights the bridge's LED red while we listen. Best-effort: a
            // disconnected bridge must never block dictation.
            launch { runCatching { link.setListening(true) } }
            val started = System.currentTimeMillis()

            val meter = launch {
                while (isActive) {
                    // Warn before an automatic stop so it never feels arbitrary.
                    val stopIn = _settings.value.silenceStopSeconds * 1000L
                    val quiet = recorder.silenceMs
                    val countdown = if (stopIn > 0 && quiet > 0) {
                        ((stopIn - quiet + 999) / 1000).toInt()
                    } else 0
                    _ui.value = _ui.value.copy(
                        level = recorder.level,
                        elapsedMs = System.currentTimeMillis() - started,
                        statusLine = if (countdown in 1..3) "Ending in ${countdown}s…" else "",
                    )
                    delay(60)
                }
            }
            if (_settings.value.streaming && (liveModelReady || ensureLiveModelLoaded())) {
                liveJob = launch { livePassLoop() }
            }

            // MedASR and Parakeet have independent ORT sessions. During natural
            // pauses they can finalize completed speech while the microphone
            // continues to capture the next thought, reducing the work left after Stop.
            val medAsrSegments = if (selectedModel.engine != AsrEngine.WHISPER) {
                MedAsrSegmentAccumulator()
            } else null
            val medAsrSegmentJob = medAsrSegments?.let { segments ->
                launch { medAsrSegmentLoop(selectedModel.engine, segments) }
            }

            val audio = recorder.record()
            val endedBySilence = recorder.stoppedBySilence
            launch { runCatching { link.setListening(false) } }
            meter.cancel()

            // A live pass may hold the native context; abort it and wait for the
            // lock before the final pass, otherwise the two serialise badly.
            // Aborts an in-flight live pass. The abort flag is process-wide, so
            // the live job must be joined before the final pass starts.
            liveTranscriber.cancel()
            liveJob?.cancelAndJoin()
            liveJob = null
            _ui.value = _ui.value.copy(level = 0f, partial = "")

            // A successful recording gives the segment loop a finite sample
            // count and it exits after its current useful inference. If capture
            // failed before producing audio, cancel its initial wait instead.
            if (audio.isSuccess) medAsrSegmentJob?.join()
            else medAsrSegmentJob?.cancelAndJoin()

            val pcm = audio.getOrElse {
                _ui.value = _ui.value.copy(phase = Phase.IDLE, error = it.message)
                return@launch
            }
            if (pcm.size < Recorder.SAMPLE_RATE * MIN_AUDIO_SECONDS) {
                _ui.value = _ui.value.copy(phase = Phase.IDLE, statusLine = "Too short")
                return@launch
            }

            _ui.value = _ui.value.copy(phase = Phase.TRANSCRIBING, statusLine = "Transcribing…")
            val t0 = System.currentTimeMillis()
            val s = _settings.value
            val out = when (selectedModel.engine) {
                AsrEngine.MEDASR, AsrEngine.PARAKEET -> {
                    val segments = checkNotNull(medAsrSegments)
                    val tail = segments.remaining(pcm)
                    val tailResult = if (tail.size >= MEDASR_MIN_TAIL_SAMPLES) {
                        transcribeSegment(
                            engine = selectedModel.engine,
                            pcm = tail,
                            initialLmState = segments.lmState,
                            isFinalSegment = true,
                            referenceSpeechLevel = segments.speechLevel,
                        ).map { it.text }
                    } else {
                        Result.success("")
                    }
                    tailResult.map(segments::merge)
                }
                AsrEngine.WHISPER -> transcriber.transcribe(
                    pcm = pcm,
                    language = s.language,
                    vocabularyPrompt = whisperPromptFor(s),
                    beamSize = s.beamSize,
                    threads = fullThreads(),
                    audioCtx = audioCtxFor(pcm.size / Recorder.SAMPLE_RATE.toFloat()),
                )
            }
            val took = System.currentTimeMillis() - t0
            Log.d(
                "beambox-perf",
                "final pass: ${took}ms for %.1fs audio, threads=%d beam=%d ctx=%d"
                    .format(pcm.size / Recorder.SAMPLE_RATE.toFloat(), fullThreads(), s.beamSize,
                            audioCtxFor(pcm.size / Recorder.SAMPLE_RATE.toFloat())),
            )

            out.fold(
                onSuccess = { rawText ->
                    val punctuated = if (s.spokenPunctuation) {
                        runCatching { SpokenPunctuation.convert(rawText) }
                            .onFailure {
                                // Formatting is optional. A malformed spoken-punctuation
                                // rule must never discard a successful transcription or
                                // crash the app.
                                Log.e("beambox-punctuation", "Punctuation conversion failed", it)
                            }
                            .getOrElse { rawText.replace("</s>", "").trim() }
                    } else {
                        rawText.replace("</s>", "").trim()
                    }
                    val txt = Corrections.apply(punctuated, s.corrections)
                    // Anything the user changed before dictating more is a correction too.
                    learnFromEdits()
                    val existing = _ui.value.transcript
                    val merged = TranscriptText.append(existing, txt)
                    reviewedText = merged
                    _ui.value = _ui.value.copy(
                        phase = Phase.IDLE,
                        transcript = merged,
                        statusLine = "%.0fs audio · %.1fs".format(
                            pcm.size / Recorder.SAMPLE_RATE.toFloat(), took / 1000f,
                        ),
                    )
                    // Only auto-send sends by itself. A silence stop ends recording,
                    // nothing more: with auto-send off the user still reviews and
                    // taps Send.
                    if (s.effectiveAutoSend && TranscriptText.hasContent(txt)) send()
                },
                onFailure = {
                    _ui.value = _ui.value.copy(phase = Phase.IDLE, error = it.message)
                },
            )
        }
    }

    private suspend fun medAsrSegmentLoop(engine: AsrEngine, segments: MedAsrSegmentAccumulator) {
        var pauseHandled = false
        while (kotlin.coroutines.coroutineContext[Job]?.isActive != false) {
            if (!recorder.isRecording) {
                // At launch, AudioRecord may not have started yet. Once samples
                // exist, false means recording has ended and the final tail is stable.
                if (recorder.recordedSamples > 0) break
                delay(40)
                continue
            }

            val quietMs = recorder.silenceMs
            if (quietMs < MEDASR_RESUME_MS) pauseHandled = false
            if (!pauseHandled && quietMs >= MEDASR_SEGMENT_PAUSE_MS) {
                // Null until the pause is as long in captured samples, which can
                // trail the wall clock by a read buffer; the next tick retries.
                val slice = recorder.snapshotToPause(
                    segments.processedSamples,
                    (Recorder.SAMPLE_RATE * MEDASR_SEGMENT_PAUSE_MS / 1000).toInt(),
                )
                if (slice != null) pauseHandled = true
                if (slice != null && slice.pcm.size >= Recorder.SAMPLE_RATE * MEDASR_MIN_SEGMENT_SECONDS) {
                    val started = System.currentTimeMillis()
                    medAsrSegmentBusy = true
                    try {
                        transcribeSegment(
                            engine = engine,
                            pcm = slice.pcm,
                            initialLmState = segments.lmState,
                            isFinalSegment = false,
                            referenceSpeechLevel = segments.speechLevel,
                        ).fold(
                            onSuccess = { chunk ->
                                segments.commit(slice.endSample, chunk.text, chunk.endLmState, chunk.speechLevel)
                                Log.d(
                                    "beambox-perf",
                                    "$engine segment: ${System.currentTimeMillis() - started}ms " +
                                        "for %.1fs; final tail starts at %.1fs".format(
                                            slice.pcm.size / Recorder.SAMPLE_RATE.toFloat(),
                                            segments.processedSamples / Recorder.SAMPLE_RATE.toFloat(),
                                        ),
                                )
                            },
                            onFailure = {
                                // Leave processedSamples unchanged. The final pass
                                // will retry this audio, so a failed early pass can
                                // affect latency but never lose dictated words.
                                Log.w("beambox-medasr", "Incremental segment failed", it)
                            },
                        )
                    } finally {
                        medAsrSegmentBusy = false
                    }
                }
            }
            delay(100)
        }
    }

    /**
     * Re-transcribes a trailing window repeatedly so text appears while the user
     * is still speaking. Accurate mode spends a little more time on encoder
     * context and beam search; the final pass still replaces this provisional text.
     */
    private suspend fun livePassLoop() {
        val s = _settings.value
        val profile = liveProfile(s.liveBeamSize)
        var lastPassMs = 0L
        while (kotlin.coroutines.coroutineContext[Job]?.isActive != false) {
            val secs = recorder.recordedSeconds
            when {
                secs < MIN_AUDIO_SECONDS -> Unit
                secs > LIVE_MAX_SECONDS -> {
                    if (!_ui.value.livePreviewPaused) {
                        _ui.value = _ui.value.copy(livePreviewPaused = true)
                    }
                }
                medAsrSegmentBusy -> Unit
                else -> {
                    val t0 = System.currentTimeMillis()
                    val snap = recorder.snapshot(profile.windowSeconds)
                    liveTranscriber.transcribe(
                        pcm = snap,
                        language = s.language,
                        vocabularyPrompt = whisperPromptFor(s),
                        beamSize = profile.beamSize,
                        threads = fullThreads(),
                        audioCtx = profile.audioCtx,
                    ).onSuccess { txt ->
                        // A cancelled pass yields "", which would blank the
                        // preview; keep the last good text instead.
                        if (recorder.isRecording && txt.isNotBlank()) {
                            _ui.value = _ui.value.copy(partial = Corrections.apply(txt, s.corrections))
                        }
                    }
                    // Idle for a fraction of the work just done, so a slow pass
                    // cannot pin the CPU and thermally throttle the final pass.
                    lastPassMs = System.currentTimeMillis() - t0
                    Log.d(
                        "beambox-perf",
                        "live pass: ${lastPassMs}ms for %.1fs audio, threads=%d beam=%d ctx=%d"
                            .format(snap.size / Recorder.SAMPLE_RATE.toFloat(),
                                    fullThreads(), profile.beamSize, profile.audioCtx),
                    )
                }
            }
            delay(maxOf(LIVE_INTERVAL_MS, lastPassMs / 2))
        }
    }

    // More threads is not monotonically better: phone cores are heterogeneous, and
    // past ~6 the synchronisation cost outweighs the extra little cores.
    private fun fullThreads() = Runtime.getRuntime().availableProcessors().coerceIn(4, 6)

    private data class LiveProfile(
        val beamSize: Int,
        val windowSeconds: Float,
        val audioCtx: Int,
    )

    /**
     * 768 encoder frames cover roughly 15 seconds. Accurate mode leaves more
     * acoustic context around phrase boundaries and considers three token paths.
     */
    private fun liveProfile(beamSize: Int) = if (beamSize > 1) {
        LiveProfile(beamSize = 3, windowSeconds = 18f, audioCtx = 1024)
    } else {
        LiveProfile(beamSize = 1, windowSeconds = 14f, audioCtx = 768)
    }

    /**
     * whisper always encodes a padded 30s window, so a 5s utterance otherwise
     * costs the same as a 30s one — which is most of the wait after you stop
     * speaking. Trimming the encoder context to cover just the real audio, plus
     * a generous margin, removes that padding cost. Anything approaching a full
     * window still runs at full context, so long dictations are unaffected.
     */
    private fun audioCtxFor(seconds: Float): Int {
        val needed = (seconds / 30f * 1500f).toInt() + 300
        return needed.coerceIn(512, 1500)
    }



    // ---- bridge ------------------------------------------------------------

    fun scan() = link.startScan()
    fun stopScan() = link.stopScan()

    fun connect(address: String) {
        viewModelScope.launch {
            if (link.connect(address)) {
                updateSettings { it.copy(lastDevice = address) }
                val s = _settings.value
                link.applySettings(s.hostOs, s.keyDelayMs, s.effectivePressEnter, false,
                s.outputTarget, s.effectivePasteChar.firstOrNull(), s.hostLayout)
                link.ping()
            }
        }
    }

    fun disconnect() = link.disconnect()

    fun cancelSend() {
        sendJob?.cancel()
        sendJob = null
        _ui.value = _ui.value.copy(phase = Phase.IDLE, countdown = 0, statusLine = "Cancelled")
    }

    /**
     * What a send was approved against: the text, the exact bridge connection and
     * the typing options. The phone cannot know which window on the computer has
     * focus; it can only refuse when anything it does know has changed.
     */
    private data class SendApproval(
        val transcript: String,
        val typedChars: Int,
        val address: String,
        val session: Int,
        val options: SendOptions,
    )

    private data class SendOptions(
        val hostOs: HostOs,
        val hostLayout: HostLayout,
        val outputTarget: OutputTarget,
        val keyDelayMs: Int,
        val pressEnter: Boolean,
        val pasteChar: Char?,
        val softBreaks: Boolean,
        val clinical: Boolean,
    )

    private var pendingApproval: SendApproval? = null

    private fun currentOptions(s: Settings = _settings.value) = SendOptions(
        s.hostOs, s.hostLayout, s.outputTarget, s.keyDelayMs, s.effectivePressEnter,
        s.effectivePasteChar.firstOrNull(), s.effectiveSoftBreaks, s.clinicalSafety,
    )

    private fun currentApproval(): SendApproval {
        val conn = link.state.value as? LinkState.Connected
        return SendApproval(
            _ui.value.transcript, _ui.value.typedChars,
            conn?.address ?: "", conn?.session ?: -1, currentOptions(),
        )
    }

    /** Why [approved] no longer holds, or null if it still does. */
    private fun approvalProblem(approved: SendApproval, checkText: Boolean): String? {
        val conn = link.state.value as? LinkState.Connected
        return when {
            conn == null || conn.session != approved.session || conn.address != approved.address ->
                "The bridge disconnected or reconnected"
            currentOptions() != approved.options -> "Typing settings changed"
            checkText && (_ui.value.transcript != approved.transcript ||
                _ui.value.typedChars != approved.typedChars) -> "The text changed"
            else -> null
        }
    }

    /** Typing goes ahead only after the user saw where it goes, and only if nothing changed since. */
    fun confirmSend() {
        _ui.value = _ui.value.copy(confirmSend = null)
        val approved = pendingApproval ?: return
        pendingApproval = null
        approvalProblem(approved, checkText = true)?.let { problem ->
            _ui.value = _ui.value.copy(error = "$problem since you confirmed. Nothing was typed; check and send again.")
            return
        }
        startSend(approved)
    }

    fun dismissSendConfirmation() {
        pendingApproval = null
        _ui.value = _ui.value.copy(confirmSend = null)
    }

    /**
     * The app left the screen: a countdown or an unanswered confirmation no longer
     * reflects what the user is looking at, so neither goes ahead. Typing that has
     * already started is left to finish its current piece and checks again.
     */
    fun onAppBackgrounded() {
        if (pendingApproval != null || _ui.value.confirmSend != null) {
            pendingApproval = null
            _ui.value = _ui.value.copy(confirmSend = null, statusLine = "Send cancelled: the app left the screen")
        }
        if (_ui.value.phase == Phase.COUNTDOWN) {
            sendJob?.cancel()
            sendJob = null
            _ui.value = _ui.value.copy(
                phase = Phase.IDLE, countdown = 0,
                statusLine = "Send cancelled: the app left the screen",
            )
        }
    }

    fun send() {
        val plan = SendPlan.of(_ui.value.transcript, _ui.value.typedChars)
        val text = plan.text
        if (!TranscriptText.hasContent(text) || _ui.value.phase !in setOf(Phase.IDLE)) return
        val approval = currentApproval()
        val st = _settings.value
        val untypable = TypingSafety.untypable(text, st.hostOs, st.hostLayout)
        if (st.clinicalSafety && untypable.isNotEmpty()) {
            // Confidential text must arrive whole: refuse rather than type it with gaps.
            _ui.value = _ui.value.copy(
                error = "This computer cannot type ${untypable.joinToString(" ")}. Edit them out, then send.",
            )
            return
        }
        if (st.clinicalSafety || untypable.isNotEmpty()) {
            val conn = link.state.value as? LinkState.Connected
            val via = if (st.outputTarget == OutputTarget.Bluetooth) "as a Bluetooth keyboard" else "over its USB cable"
            val os = when (st.hostOs) { HostOs.MAC -> "Mac"; HostOs.WINDOWS -> "Windows"; HostOs.LINUX -> "Linux" }
            pendingApproval = approval
            _ui.value = _ui.value.copy(
                confirmSend = SendConfirmation(
                    destination = if (conn == null) "No bridge connected"
                        else "${conn.deviceName}, typing $via into whichever window has focus on the $os " +
                            "computer (${st.hostLayout.label} layout)",
                    characters = text.length,
                    untypable = untypable,
                ),
            )
            return
        }
        startSend(approval)
    }

    private fun startSend(approved: SendApproval) {
        // Everything below comes from the approval, never from live state.
        val plan = SendPlan.of(approved.transcript, approved.typedChars)
        val text = plan.text
        val resending = plan.resending
        if (!TranscriptText.hasContent(text) || _ui.value.phase !in setOf(Phase.IDLE)) return
        learnFromEdits()
        // The mirror counts from where this send starts: the whole text for a repeat.
        val typedBefore = if (resending) 0 else approved.typedChars
        val opts = approved.options

        sendJob = viewModelScope.launch {
            val initialConnection = link.state.value as? LinkState.Connected
            if (initialConnection == null) {
                _ui.value = _ui.value.copy(error = "Not connected to a bridge")
                return@launch
            }
            if (initialConnection.protocolCompatible != true) {
                _ui.value = _ui.value.copy(error = "Bridge firmware is not ready or needs updating")
                return@launch
            }
            if (!initialConnection.host.isReady) {
                _ui.value = _ui.value.copy(error = hostNotReadyMessage(initialConnection.host))
                return@launch
            }

            // A grace period so the user can click into the right window before
            // any keystroke is emitted. HID cannot tell us where focus is, so
            // this is the honest substitute.
            val lead = _settings.value.sendDelaySeconds
            when {
                lead > 0 -> {
                    _ui.value = _ui.value.copy(phase = Phase.COUNTDOWN)
                    for (n in lead downTo 1) {
                        _ui.value = _ui.value.copy(countdown = n, statusLine = "Typing in $n…")
                        delay(1000)
                        approvalProblem(approved, checkText = true)?.let { problem ->
                            _ui.value = _ui.value.copy(
                                phase = Phase.IDLE, countdown = 0, statusLine = "",
                                error = "$problem during the countdown. Nothing was typed.",
                            )
                            return@launch
                        }
                    }
                    _ui.value = _ui.value.copy(countdown = 0)
                }
            }

            _ui.value = _ui.value.copy(phase = Phase.SENDING, statusLine = "Sending…", error = null)
            val currentConnection = link.state.value as? LinkState.Connected
            if (currentConnection == null || currentConnection.protocolCompatible != true ||
                !currentConnection.host.isReady
            ) {
                _ui.value = _ui.value.copy(
                    phase = Phase.IDLE,
                    statusLine = "",
                    error = when {
                        currentConnection == null -> "Bridge disconnected during the countdown"
                        currentConnection.protocolCompatible != true ->
                            "Bridge firmware is not ready or needs updating"
                        else -> hostNotReadyMessage(currentConnection.host)
                    },
                )
                return@launch
            }
            approvalProblem(approved, checkText = true)?.let { problem ->
                _ui.value = _ui.value.copy(
                    phase = Phase.IDLE, statusLine = "",
                    error = "$problem. Nothing was typed; check and send again.",
                )
                return@launch
            }
            if (!link.applySettings(opts.hostOs, opts.keyDelayMs, opts.pressEnter, false,
                opts.outputTarget, opts.pasteChar, opts.hostLayout)) {
                _ui.value = _ui.value.copy(
                    phase = Phase.IDLE,
                    statusLine = "",
                    error = "Could not apply bridge settings",
                )
                return@launch
            }
            // The bridge stages at most MAX_TEXT_BYTES per commit, so a long
            // dictation goes as several commits. Enter, if enabled, is pressed
            // only after the last one.
            val pieces = splitForBridge(text, Proto.MAX_TEXT_BYTES)
            val totalBytes = text.toByteArray(Charsets.UTF_8).size.coerceAtLeast(1)
            var sentChars = 0
            var sentBytes = 0
            var failure: Throwable? = null
            for ((i, piece) in pieces.withIndex()) {
                val last = i == pieces.lastIndex
                // Re-check before every piece: a reconnect may mean another
                // computer, and changed options mean a different approval.
                approvalProblem(approved, checkText = false)?.let { problem ->
                    failure = IllegalStateException("$problem while typing")
                }
                if (failure != null) break
                if (pieces.size > 1 && !link.applySettings(opts.hostOs, opts.keyDelayMs,
                        opts.pressEnter && last, false, opts.outputTarget,
                        opts.pasteChar, opts.hostLayout)
                ) {
                    failure = IllegalStateException("Could not apply bridge settings")
                    break
                }
                val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
                val fw = (link.state.value as? LinkState.Connected)?.firmwareVersion
                val wire = TypingSafety.bridgeText(piece, opts.softBreaks, fw, strict = opts.clinical)
                val result = link.sendText(wire) { p ->
                    val pct = ((sentBytes + p * pieceBytes) / totalBytes * 100).roundToInt()
                    _ui.value = _ui.value.copy(statusLine = "Sending $pct%")
                }
                failure = result.exceptionOrNull()
                if (failure != null) break
                sentChars += piece.length
                sentBytes += pieceBytes
                if (!last) {
                    // Record each finished piece so a later failure never retypes it.
                    _ui.value = _ui.value.copy(
                        typedChars = (typedBefore + sentChars).coerceAtMost(_ui.value.transcript.length),
                    )
                }
            }
            val error = failure
            mirrorTrusted = error == null || sentChars > 0 ||
                (error as? BridgeOperationException)?.mayHaveTyped == true
            if (error == null) {
                // The text stays put: it now mirrors the latest copy on the computer, so
                // deleting a word still erases the characters just before the cursor.
                _ui.value = _ui.value.copy(
                    phase = Phase.IDLE,
                    typedChars = _ui.value.transcript.length,
                    statusLine = if (resending) "Typed again" else "Typed",
                )
            } else {
                // A partial send leaves the mirror uncertain; trust the
                // bridge's own count of what it managed to type of this piece.
                val bridgeTyped = (link.state.value as? LinkState.Connected)?.undoable ?: 0
                val mayHaveTyped = (error as? BridgeOperationException)?.mayHaveTyped == true
                val confirmed = typedBefore + sentChars
                _ui.value = _ui.value.copy(
                    phase = Phase.IDLE,
                    error = error.message,
                    statusLine = "",
                    typedChars = when {
                        mayHaveTyped -> confirmed + bridgeTyped
                        sentChars > 0 -> confirmed
                        else -> _ui.value.typedChars
                    }.coerceAtMost(_ui.value.transcript.length),
                )
            }
        }
    }

    private fun hostNotReadyMessage(host: HostState): String = when (host) {
        // Over Bluetooth, NoUsb means no computer has subscribed to the keyboard
        // service rather than an unplugged cable.
        HostState.NoUsb ->
            if (_settings.value.outputTarget == OutputTarget.Bluetooth) {
                "Pair the bridge to the computer as a Bluetooth keyboard"
            } else {
                "Plug the bridge into the computer before sending"
            }
        HostState.Asleep -> "Wake the connected computer before sending"
        HostState.Awake, HostState.Bound, HostState.BluetoothHost -> "Bridge is ready"
    }

    fun updateBridgeFirmware() {
        if (_otaState.value is OtaState.Updating || _otaState.value is OtaState.Rebooting) return
        viewModelScope.launch {
            val binary = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().assets.open("bridge-firmware.bin").use { it.readBytes() }
                }
            }.getOrElse {
                _otaState.value = OtaState.Failed("No bridge firmware bundled in this APK")
                return@launch
            }
            _otaState.value = OtaState.Updating(0f)
            val result = link.updateFirmware(binary) { p ->
                _otaState.value = OtaState.Updating(p)
            }
            result.fold(
                onSuccess = {
                    _otaState.value = OtaState.Rebooting
                    delay(3_000)
                    _otaState.value = OtaState.Done
                },
                onFailure = {
                    _otaState.value = OtaState.Failed(it.message ?: "Firmware update failed")
                },
            )
        }
    }

    // ---- auto-reconnect ----------------------------------------------------

    private var autoReconnect: Job? = null

    /**
     * Keeps the bridge connected without the user tapping anything. Each attempt
     * waits in the background until the bridge is switched on, so there is no
     * polling; the backoff only paces attempts that fail straight away.
     */
    fun startAutoReconnect() {
        if (autoReconnect?.isActive == true) return
        autoReconnect = viewModelScope.launch {
            var backoffMs = 2_000L
            Log.d("beambox-auto", "auto-reconnect loop started")
            while (isActive) {
                val address = _settings.value.lastDevice
                val state = link.state.value
                // A failed attempt leaves the link in Error, not Disconnected;
                // retrying only from Disconnected meant one failure stopped
                // auto-reconnect permanently.
                val idle = state is LinkState.Disconnected || state is LinkState.Error
                if (address.isNotBlank() && idle) {
                    if (BuildConfig.DEBUG) Log.d("beambox-auto", "attempting $address from $state")
                    if (link.connect(address, waitForBridge = true)) {
                        Log.d("beambox-auto", "connected")
                        backoffMs = 2_000L
                        val s = _settings.value
                        link.applySettings(
                            s.hostOs, s.keyDelayMs, s.effectivePressEnter, false,
                            s.outputTarget, s.effectivePasteChar.firstOrNull(), s.hostLayout,
                        )
                        link.ping()
                    } else {
                        backoffMs = (backoffMs * 2).coerceAtMost(10_000L)
                        Log.d("beambox-auto", "failed; next try in ${backoffMs}ms")
                    }
                } else {
                    Log.d("beambox-auto", "skip: addr=${address.isNotBlank()} state=$state")
                }
                delay(backoffMs)
            }
        }
    }

    fun stopAutoReconnect() {
        autoReconnect?.cancel()
        autoReconnect = null
    }

    override fun onCleared() {
        recorder.stop()
        liveJob?.cancel()
        sendJob?.cancel()
        transcriber.cancel()
        medAsrTranscriber.cancel()
        parakeetTranscriber.cancel()
        liveTranscriber.cancel()
        transcriber.close()
        medAsrTranscriber.close()
        parakeetTranscriber.close()
        liveTranscriber.close()
        sileroVad?.close()
        link.disconnect()
        super.onCleared()
    }
}
