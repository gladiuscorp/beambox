package com.beambox.app.ui

import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.FileOpen
import com.beambox.app.BuildConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beambox.app.asr.DownloadState
import com.beambox.app.asr.AsrEngine
import com.beambox.app.asr.WhisperModel
import com.beambox.app.ble.HostLayout
import com.beambox.app.ble.HostOs
import com.beambox.app.ble.LinkState
import com.beambox.app.ble.OutputTarget
import kotlin.math.roundToInt

// Plain-language presets for whisper's beam width. The native number is an
// implementation detail; people need to understand the latency tradeoff.
private enum class Quality(val label: String, val beam: Int, val note: String) {
    FAST("Fast", 1, "Quickest for everyday dictation."),
    BALANCED("Balanced", 3, "A little slower with fewer mistakes."),
    ACCURATE("Accurate", 5, "Slowest; best for names and jargon."),
    ;

    companion object {
        fun nearest(beam: Int) = entries.minBy { kotlin.math.abs(it.beam - beam) }
    }
}

private enum class LiveQuality(val label: String, val beam: Int, val note: String) {
    FAST("Fast", 1, "Lowest preview delay."),
    ACCURATE("Accurate", 3, "More context and steadier words."),
    ;

    companion object {
        fun nearest(beam: Int) = if (beam > 1) ACCURATE else FAST
    }
}

private val Languages = listOf(
    "auto" to "Detect automatically",
    "en" to "English",
    "de" to "German",
    "fr" to "French",
    "es" to "Spanish",
    "it" to "Italian",
    "pt" to "Portuguese",
    "nl" to "Dutch",
    "pl" to "Polish",
    "ru" to "Russian",
    "tr" to "Turkish",
    "ar" to "Arabic",
    "hi" to "Hindi",
    "zh" to "Chinese",
    "ja" to "Japanese",
    "ko" to "Korean",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    settings: Settings,
    isPresent: (WhisperModel) -> Boolean,
    downloads: Map<String, DownloadState>,
    onChange: (Settings) -> Unit,
    onDownload: (WhisperModel) -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: (WhisperModel) -> Unit,
    onBack: () -> Unit,
    snackbarHost: SnackbarHostState,
    linkState: LinkState = LinkState.Disconnected,
    bundledFirmwareVersion: Int? = null,
    otaState: OtaState = OtaState.Idle,
    onUpdateBridgeFirmware: () -> Unit = {},
    onImportModels: () -> Unit = {},
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    var languageOpen by remember { mutableStateOf(false) }
    val activeDownload = WhisperModel.entries.firstOrNull {
        downloads[it.id] is DownloadState.Downloading
    }
    val download = onDownload

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHost) },
        topBar = {
            CenterAlignedTopAppBar(
                colors = brandTopBarColors(),
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsGroup(
                title = "Recognition",
                subtitle = "Language and the model used after you stop speaking.",
            ) {
                ExposedDropdownMenuBox(
                    expanded = languageOpen,
                    onExpandedChange = { languageOpen = it },
                ) {
                    OutlinedTextField(
                        value = Languages.firstOrNull { it.first == settings.language }?.second
                            ?: settings.language,
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text("Spoken language") },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(languageOpen)
                        },
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                    )
                    ExposedDropdownMenu(languageOpen, { languageOpen = false }) {
                        Languages.forEach { (code, name) ->
                            DropdownMenuItem(
                                text = { Text(name) },
                                onClick = {
                                    onChange(settings.withLanguage(code))
                                    languageOpen = false
                                },
                                trailingIcon = {
                                    if (settings.language == code) {
                                        Icon(Icons.Default.Check, contentDescription = null)
                                    }
                                },
                            )
                        }
                    }
                }

                ModelPicker(
                    label = "Final transcript model",
                    selected = settings.model,
                    models = WhisperModel.entries.filter {
                        it.supportsFinal &&
                            (BuildConfig.MEDASR || it != WhisperModel.MEDASR ||
                                it.downloadable || isPresent(it))
                    },
                    language = settings.language,
                    downloads = downloads,
                    activeDownload = activeDownload,
                    isPresent = isPresent,
                    onSelect = { onChange(settings.copy(model = it)) },
                    onDownload = download,
                    onCancelDownload = onCancelDownload,
                    onDelete = onDelete,
                )
                OutlinedButton(onClick = onImportModels, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Import model files")
                }
                Text(
                    "Already have a model, such as MedASR, in Downloads? Pick all of its files " +
                        "at once. Each is checked against the known file before it is installed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                SwitchSetting("Convert spoken punctuation", settings.spokenPunctuation) {
                    onChange(settings.copy(spokenPunctuation = it))
                }
                Text(
                    "Saying “period”, “comma”, “question mark”, “colon”, “new line”, or “new " +
                        "paragraph” types the symbol. Say “literal period” to keep the word.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (settings.model.engine == AsrEngine.WHISPER) {
                    val quality = Quality.nearest(settings.beamSize)
                    ChoiceButtons(
                        label = "Final accuracy",
                        choices = Quality.entries.map { it.label },
                        selected = Quality.entries.indexOf(quality),
                        note = quality.note,
                        onSelect = { onChange(settings.copy(beamSize = Quality.entries[it].beam)) },
                    )

                    OutlinedTextField(
                        value = settings.vocabulary,
                        onValueChange = { onChange(settings.copy(vocabulary = it)) },
                        label = { Text("Names and vocabulary") },
                        placeholder = { Text("Kubernetes, Anthropic, Aziz…") },
                        supportingText = { Text("Add words the model should spell correctly.") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                } else {
                    Text(
                        if (settings.model.engine == AsrEngine.PARAKEET) {
                            "Parakeet writes its own punctuation and capitals and transcribes " +
                                "during your pauses. It is a general English model, so the " +
                                "corrections list below is the way to teach it drug names. " +
                                "Whisper beam and vocabulary controls do not apply."
                        } else {
                            "MedASR is optimized for English medical dictation. It checks every " +
                                "spelling against Google's medical language model on the phone, so " +
                                "Whisper beam and vocabulary controls do not apply."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            CorrectionsGroup(
                corrections = settings.corrections,
                onChange = { onChange(settings.copy(corrections = it)) },
            )

            SettingsGroup(
                title = "Live preview",
                subtitle = "Provisional text shown while you speak.",
            ) {
                SwitchSetting("Show text as I speak", settings.streaming) {
                    onChange(settings.copy(streaming = it))
                }
                if (settings.streaming) {
                    ModelPicker(
                        label = "Preview model",
                        selected = settings.liveModel,
                        models = WhisperModel.entries.filter { it.supportsLive },
                        language = settings.language,
                        downloads = downloads,
                        activeDownload = activeDownload,
                        isPresent = isPresent,
                        onSelect = { onChange(settings.copy(liveModel = it)) },
                        onDownload = download,
                        onCancelDownload = onCancelDownload,
                        onDelete = onDelete,
                    )

                    val quality = LiveQuality.nearest(settings.liveBeamSize)
                    ChoiceButtons(
                        label = "Preview accuracy",
                        choices = LiveQuality.entries.map { it.label },
                        selected = LiveQuality.entries.indexOf(quality),
                        note = quality.note,
                        onSelect = {
                            onChange(settings.copy(liveBeamSize = LiveQuality.entries[it].beam))
                        },
                    )
                }
            }

            SettingsGroup(
                title = "Typing",
                subtitle = "How the bridge types into your computer.",
            ) {
                Text("Send keystrokes over", style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    OutputTarget.entries.forEachIndexed { index, t ->
                        SegmentedButton(
                            selected = settings.outputTarget == t,
                            onClick = { onChange(settings.copy(outputTarget = t)) },
                            shape = SegmentedButtonDefaults.itemShape(index, OutputTarget.entries.size),
                        ) { Text(if (t == OutputTarget.Usb) "USB cable" else "Bluetooth") }
                    }
                }
                Text(
                    if (settings.outputTarget == OutputTarget.Usb)
                        "The bridge types through its USB port into the computer it is plugged into."
                    else
                        "The bridge pairs to the computer as a Bluetooth keyboard, so its USB port "
                            + "only needs power. Pair it from the computer's Bluetooth settings "
                            + "within two minutes of powering it on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text("Receiving computer's layout", style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    HostLayout.entries.forEachIndexed { index, l ->
                        SegmentedButton(
                            selected = settings.hostLayout == l,
                            onClick = { onChange(settings.copy(hostLayout = l)) },
                            shape = SegmentedButtonDefaults.itemShape(index, HostLayout.entries.size),
                        ) { Text(l.label) }
                    }
                }
                Text(
                    "Set UK if @ comes out missing or swapped with a quote. Remote sessions "
                        + "often apply a different layout than the machine in front of you.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text("Computer", style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    HostOs.entries.forEachIndexed { index, os ->
                        SegmentedButton(
                            selected = settings.hostOs == os,
                            onClick = { onChange(settings.copy(hostOs = os)) },
                            shape = SegmentedButtonDefaults.itemShape(index, HostOs.entries.size),
                        ) { Text(os.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    }
                }

                Text(
                    if (settings.sendDelaySeconds == 0) "Send delay: none"
                    else "Send delay: ${settings.sendDelaySeconds} seconds",
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = settings.sendDelaySeconds.toFloat(),
                    onValueChange = {
                        onChange(settings.copy(sendDelaySeconds = it.roundToInt()))
                    },
                    valueRange = 0f..10f,
                    steps = 9,
                )

                OutlinedTextField(
                    value = settings.pasteChar,
                    onValueChange = { onChange(settings.copy(pasteChar = it.take(1))) },
                    label = { Text("Paste this character instead of typing it") },
                    placeholder = { Text("@") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Last resort for a character the remote session refuses to type. "
                        + "Copy it once on the computer, and the bridge sends Ctrl+V "
                        + "(Cmd+V on Mac) wherever it appears. Warning: it pastes whatever "
                        + "is on the computer's clipboard at that moment, which may be "
                        + "something private. Off in Clinical Safety Mode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                SwitchSetting("Clinical Safety Mode", settings.clinicalSafety) {
                    onChange(settings.copy(clinicalSafety = it))
                }
                Text(
                    "For confidential dictation. Every send asks first and shows which bridge "
                        + "and computer the text goes to, and is called off if either changes. "
                        + "Never presses Enter, Shift+Enter or Tab (line breaks become spaces), "
                        + "never pastes the clipboard, never sends on its own, never erases text "
                        + "on the computer, and warns about characters that cannot be typed. "
                        + "Nothing from dictation is saved on the phone, and your edits do not "
                        + "teach it corrections.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchSetting("Press Enter when done", settings.pressEnter && !settings.clinicalSafety) {
                    if (!settings.clinicalSafety) onChange(settings.copy(pressEnter = it))
                }
                SwitchSetting("Send when dictation stops", settings.autoSend && !settings.clinicalSafety) {
                    if (!settings.clinicalSafety) onChange(settings.copy(autoSend = it))
                }
                SwitchSetting("New lines don't submit (Shift+Enter)", settings.softLineBreaks && !settings.clinicalSafety) {
                    if (!settings.clinicalSafety) onChange(settings.copy(softLineBreaks = it))
                }
                Text(
                    "Saying \"new line\" or \"new paragraph\" types Shift+Enter, which adds a line "
                        + "in documents and chat boxes without sending the message. Some forms still "
                        + "submit on Shift+Enter, so Clinical Safety Mode types a space instead.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchSetting("Save unsent text on this phone", settings.keepDrafts && !settings.clinicalSafety) {
                    if (!settings.clinicalSafety) onChange(settings.copy(keepDrafts = it))
                }
                Text(
                    "Keeps text you have not sent yet, so it survives the app closing. "
                        + "Sent text is never saved. Off keeps everything in memory only.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    if (settings.silenceStopSeconds == 0) "Stop on silence: off"
                    else "Stop after ${settings.silenceStopSeconds}s of silence",
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    "Off keeps listening until you tap Stop (up to 15 minutes). "
                        + "Enable to stop after a quiet pause; it sends only if \"Send when dictation stops\" "
                        + "is on. Quiet speech may count as silence.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = settings.silenceStopSeconds.toFloat(),
                    onValueChange = {
                        onChange(settings.copy(silenceStopSeconds = it.roundToInt()))
                    },
                    valueRange = 0f..15f,
                    steps = 14,
                )

                HorizontalDivider()
                TextButton(onClick = { advanced = !advanced }) {
                    Icon(
                        if (advanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Advanced typing")
                }
                if (advanced) {
                    Text(
                        "${settings.keyDelayMs} ms between keys",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        "Raise this only if the computer drops characters.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Slider(
                        value = settings.keyDelayMs.toFloat(),
                        onValueChange = {
                            onChange(settings.copy(keyDelayMs = it.roundToInt()))
                        },
                        valueRange = 0f..30f,
                    )
                }
            }

            if (bundledFirmwareVersion != null) {
                BridgeFirmwareGroup(
                    linkState = linkState,
                    bundledVersion = bundledFirmwareVersion,
                    otaState = otaState,
                    onUpdate = onUpdateBridgeFirmware,
                )
            }

            TextButton(onClick = { onChange(settings.copy(tutorialDone = false)) }) {
                Text("Show the tutorial again")
            }

            LicensesSection()

            Text(
                "Models and transcription stay on this phone.",
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun BridgeFirmwareGroup(
    linkState: LinkState,
    bundledVersion: Int,
    otaState: OtaState,
    onUpdate: () -> Unit,
) {
    val connected = linkState as? LinkState.Connected
    val bridgeVersion = connected?.firmwareVersion
    val updateAvailable = bridgeVersion != null && bridgeVersion < bundledVersion
    SettingsGroup(
        title = "Bridge firmware",
        subtitle = "Update the ESP32-S3 bridge wirelessly over Bluetooth — no USB cable needed.",
    ) {
        val statusText = when {
            connected == null -> "Connect to your bridge to check its firmware version (app includes v$bundledVersion)."
            !connected.supportsOta ->
                "Connected bridge does not support wireless updates yet. Flash it once over USB to enable BLE updates."
            bridgeVersion == null -> "Reading bridge firmware version… (app includes v$bundledVersion)"
            updateAvailable -> "Update available: bridge v$bridgeVersion → v$bundledVersion"
            else -> "Bridge is up to date (v$bridgeVersion)."
        }
        Text(statusText, style = MaterialTheme.typography.bodySmall)

        when (otaState) {
            is OtaState.Updating -> {
                LinearProgressIndicator(
                    progress = { otaState.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Uploading firmware… ${(otaState.progress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OtaState.Rebooting -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Verifying and rebooting bridge…", style = MaterialTheme.typography.bodySmall)
            }
            OtaState.Done -> {
                Text(
                    "Firmware updated. Bridge will reconnect automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            is OtaState.Failed -> {
                Text(
                    otaState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OtaState.Idle -> Unit
        }

        if (connected != null && connected.supportsOta &&
            otaState !is OtaState.Updating && otaState !is OtaState.Rebooting
        ) {
            Button(onClick = onUpdate) {
                Text(if (updateAvailable) "Update bridge to v$bundledVersion" else "Reinstall firmware v$bundledVersion")
            }
        }
    }
}

@Composable
private fun CorrectionsGroup(
    corrections: List<Correction>,
    onChange: (List<Correction>) -> Unit,
) {
    var heard by rememberSaveable { mutableStateOf("") }
    var meant by rememberSaveable { mutableStateOf("") }
    val typed = Corrections.create(heard, meant)

    SettingsGroup(
        title = "Corrections",
        subtitle = "Fix a misheard word in the transcript and send or dictate more, and the " +
            "phone remembers it. Fixes apply to every transcription; delete any that are wrong.",
    ) {
        if (corrections.isEmpty()) {
            Text(
                "No corrections yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        corrections.forEach { rule ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(rule.label, style = MaterialTheme.typography.bodyLarge)
                    if (!rule.hasContext) {
                        Text(
                            "Everywhere",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = { onChange(corrections - rule) }) {
                    Icon(Icons.Default.Delete, contentDescription = "Forget ${rule.label}")
                }
            }
        }

        HorizontalDivider()
        Text("Add one yourself", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = heard,
            onValueChange = { heard = it },
            label = { Text("Transcribed as") },
            placeholder = { Text("back dressing") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = meant,
            onValueChange = { meant = it },
            label = { Text("Type instead") },
            placeholder = { Text("VAC dressing") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                typed?.let { onChange(Corrections.add(corrections, it)) }
                heard = ""
                meant = ""
            },
            enabled = typed != null,
        ) { Text("Add") }
    }
}

@Composable
private fun SettingsGroup(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPicker(
    label: String,
    selected: WhisperModel,
    models: List<WhisperModel>,
    language: String,
    downloads: Map<String, DownloadState>,
    activeDownload: WhisperModel?,
    isPresent: (WhisperModel) -> Boolean,
    onSelect: (WhisperModel) -> Unit,
    onDownload: (WhisperModel) -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: (WhisperModel) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val ordered = models.sortedWith(
        compareByDescending<WhisperModel> { language == "en" && it.englishOnly }
            .thenBy { it.totalBytes },
    )

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        OutlinedTextField(
            value = selected.label,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            supportingText = { Text(selected.blurb) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded, { expanded = false }) {
            ordered.forEach { model ->
                val compatible = model.supportsLanguage(language)
                val present = isPresent(model)
                val state = downloads[model.id]
                val status = when {
                    !compatible -> "English only"
                    state is DownloadState.Downloading -> "Downloading"
                    present -> "Downloaded"
                    else -> "${model.totalBytes / 1_000_000} MB"
                }
                DropdownMenuItem(
                    enabled = compatible,
                    text = {
                        Column {
                            Text(model.label)
                            Text(
                                status,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        onSelect(model)
                        expanded = false
                    },
                    trailingIcon = {
                        when {
                            model == selected -> Icon(Icons.Default.Check, contentDescription = null)
                            present -> Icon(Icons.Default.CheckCircle, contentDescription = null)
                            else -> Icon(Icons.Default.Download, contentDescription = null)
                        }
                    },
                )
            }
        }
    }

    ModelFileControl(
        model = selected,
        state = downloads[selected.id] ?: DownloadState.Absent,
        present = isPresent(selected),
        activeDownload = activeDownload,
        onDownload = { onDownload(selected) },
        onCancel = onCancelDownload,
        onDelete = { onDelete(selected) },
    )
}

@Composable
private fun ModelFileControl(
    model: WhisperModel,
    state: DownloadState,
    present: Boolean,
    activeDownload: WhisperModel?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    when {
        state is DownloadState.Downloading -> {
            LinearProgressIndicator(
                progress = { state.progress },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${(state.progress * 100).roundToInt()}% · " +
                        "${state.bytes / 1_000_000} of ${state.total / 1_000_000} MB",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
                IconButton(onClick = onCancel) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel download")
                }
            }
        }

        state is DownloadState.Failed -> {
            Text(
                state.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Button(onClick = onDownload) { Text("Retry download") }
        }

        present -> Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CheckCircle, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Downloaded", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Delete")
            }
        }

        model.includedInLocalBuild && !model.downloadable -> Text(
            "Not included in this APK. Rebuild after placing the converted model in " +
                "models/google-medasr.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )

        else -> Button(
            onClick = onDownload,
            enabled = activeDownload == null,
        ) {
            Icon(Icons.Default.Download, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(
                if (activeDownload == null) "Download ${model.totalBytes / 1_000_000} MB"
                else "Downloading ${activeDownload.label}…",
            )
        }
    }
}

@Composable
private fun ChoiceButtons(
    label: String,
    choices: List<String>,
    selected: Int,
    note: String,
    onSelect: (Int) -> Unit,
) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        choices.forEachIndexed { index, choice ->
            SegmentedButton(
                selected = index == selected,
                onClick = { onSelect(index) },
                shape = SegmentedButtonDefaults.itemShape(index, choices.size),
            ) { Text(choice) }
        }
    }
    Text(
        note,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SwitchSetting(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
