package com.beambox.app.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.beambox.app.BuildConfig
import com.beambox.app.R
import com.beambox.app.asr.DownloadState
import com.beambox.app.asr.WhisperModel
import com.beambox.app.ble.Discovered
import com.beambox.app.ble.HostState
import com.beambox.app.ble.LinkState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// Traffic-light semantics, fixed rather than themed: green/amber/red must mean
// the same thing regardless of the user's wallpaper.
// Status tints from the Beambox palette (see BeamboxTheme.kt).
private val Green = Brand.Teal
private val Amber = Color(0xFFF2B200)
private val Red = Brand.Alarm
private val Blue = Color(0xFF2B6CB0)
private val Grey = Color(0xFF757575)

/** What the user needs to know about the bridge, in one place. */
private data class Status(
    val tint: Color,
    val headline: String,
    val detail: String,
    val canSend: Boolean,
)

private fun statusOf(link: LinkState): Status = when (link) {
    LinkState.Disconnected -> Status(
        Grey, "Not connected", "Tap to find your Beambox bridge.", canSend = false,
    )
    LinkState.Scanning -> Status(Blue, "Searching…", "Looking for nearby bridges.", canSend = false)
    LinkState.Connecting -> Status(Blue, "Connecting…", "Pairing with the bridge.", canSend = false)
    LinkState.Waiting -> Status(
        Grey, "Waiting for bridge", "Switch it on and it will connect by itself.", canSend = false,
    )
    is LinkState.Error -> Status(Red, "Problem", link.message, canSend = false)
    is LinkState.Connected -> if (link.protocolCompatible == false) {
        Status(
            Red, "Firmware update required",
            "Flash the matching Beambox firmware before sending text.",
            canSend = false,
        )
    } else if (link.protocolCompatible == null) {
        Status(Blue, "Checking bridge…", "Verifying the firmware protocol.", canSend = false)
    } else when (link.host) {
        HostState.NoUsb -> Status(
            Amber, "Bridge not plugged in",
            "Connect the ESP32's USB port to the computer you want to type on.",
            canSend = false,
        )
        HostState.Asleep -> Status(
            Amber, "Computer asleep",
            "The USB bus is suspended. Wake the computer first.",
            canSend = false,
        )
        HostState.Awake -> Status(
            Green, "Ready to type",
            "Click into the text field you want before sending.",
            canSend = true,
        )
        HostState.BluetoothHost -> Status(
            Green, "Ready to type",
            "Paired as a Bluetooth keyboard. Click into your text field before sending.",
            canSend = true,
        )
        HostState.Bound -> Status(
            Green, "Ready to type",
            "Keyboard is live on ${link.deviceName}. Click into your text field before sending.",
            canSend = true,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    vm: MainViewModel,
    onNeedAudioPermission: () -> Boolean,
    onNeedBlePermission: () -> Boolean,
    onDownloadStarting: () -> Unit = {},
) {
    val ui by vm.ui.collectAsState()
    val settings by vm.settings.collectAsState()
    val link by vm.linkState.collectAsState()
    val otaState by vm.otaState.collectAsState()
    val devices by vm.discovered.collectAsState()

    // Downloading MedASR in the store edition passes it on under Google's
    // HAI-DEF terms, so gate every download entry point (Settings and MainScreen).
    var medAsrTermsFor by remember { mutableStateOf<WhisperModel?>(null) }
    val download: (WhisperModel) -> Unit = { m ->
        if (m == WhisperModel.MEDASR && !BuildConfig.MEDASR && !settings.medAsrTermsAccepted) {
            medAsrTermsFor = m
        } else {
            onDownloadStarting()
            vm.downloadModel(m)
        }
    }
    medAsrTermsFor?.let { model ->
        MedAsrTermsDialog(
            onAccept = {
                medAsrTermsFor = null
                vm.updateSettings { it.copy(medAsrTermsAccepted = true) }
                onDownloadStarting()
                vm.downloadModel(model)
            },
            onDismiss = { medAsrTermsFor = null },
        )
    }

    val pickModelFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> vm.importModels(uris) }
    if (ui.importedMedAsrNeedsTerms) {
        MedAsrTermsDialog(
            onAccept = { vm.answerImportedMedAsrTerms(true) },
            onDismiss = { vm.answerImportedMedAsrTerms(false) },
        )
    }

    val passkeyRequest by vm.passkeyRequest.collectAsState()
    passkeyRequest?.let { req ->
        BridgePasskeyDialog(
            deviceName = req.deviceName,
            prefill = req.prefill,
            onSubmit = { vm.answerPasskey(it) },
            onDismiss = { vm.answerPasskey(null) },
        )
    }

    var showDevices by remember { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val status = statusOf(link)

    // Recording via AudioRecord does not count as touch input, so without this
    // the display timeout turns the screen off mid-dictation.
    val view = LocalView.current
    val keepScreenOn = ui.phase != Phase.IDLE
    DisposableEffect(view, keepScreenOn) {
        if (keepScreenOn) view.keepScreenOn = true
        onDispose {
            if (keepScreenOn) view.keepScreenOn = false
        }
    }

    ui.confirmSend?.let { c ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = vm::dismissSendConfirmation,
            title = { Text("Type ${c.characters} characters?") },
            text = {
                Column {
                    Text(c.destination)
                    if (c.untypable.isNotEmpty()) {
                        Text(
                            "These can't be typed on that computer and will be left out: " +
                                c.untypable.joinToString(" "),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = { androidx.compose.material3.TextButton(onClick = vm::confirmSend) { Text("Type it") } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = vm::dismissSendConfirmation) { Text("Cancel") } },
        )
    }

    LaunchedEffect(ui.notice) {
        ui.notice?.let { snackbar.showSnackbar(it, duration = SnackbarDuration.Long); vm.dismissNotice() }
    }
    LaunchedEffect(ui.error) {
        ui.error?.let { snackbar.showSnackbar(it); vm.dismissError() }
    }
    // Corrections save on their own; this only says so, with a way back.
    LaunchedEffect(ui.learned) {
        val rules = ui.learned
        if (rules.isEmpty()) return@LaunchedEffect
        val result = snackbar.showSnackbar(
            message = "Learned: " + rules.joinToString("; ") { it.label },
            actionLabel = "Undo",
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) vm.forgetCorrections(rules)
        vm.dismissLearned(rules)
    }
    // Keeps the bridge connected on its own; the user should never have to tap
    // Connect after the first pairing.
    LaunchedEffect(settings.lastDevice) {
        if (settings.lastDevice.isNotBlank()) {
            val hasPerm = onNeedBlePermission()
            android.util.Log.d(
                "beambox-auto",
                "effect: lastDevice='${settings.lastDevice}' perm=$hasPerm",
            )
            if (hasPerm) {
                vm.startAutoReconnect()
            }
        }
    }

    if (!settings.tutorialDone) {
        TutorialScreen(onDone = { vm.updateSettings { it.copy(tutorialDone = true) } })
        return
    }

    if (showSettings) {
        BackHandler { showSettings = false }
        SettingsScreen(
            settings = settings,
            isPresent = vm::isModelPresent,
            downloads = ui.downloads,
            onChange = { s -> vm.updateSettings { s } },
            onDownload = download,
            onCancelDownload = vm::cancelDownload,
            onDelete = vm::deleteModel,
            onBack = { showSettings = false },
            snackbarHost = snackbar,
            linkState = link,
            bundledFirmwareVersion = vm.bundledFirmwareVersion,
            otaState = otaState,
            onUpdateBridgeFirmware = vm::updateBridgeFirmware,
            onImportModels = { pickModelFiles.launch(arrayOf("*/*")) },
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                colors = brandTopBarColors(),
                navigationIcon = {
                    StatusDot(
                        tint = status.tint,
                        pulsing = link is LinkState.Scanning || link is LinkState.Connecting,
                        onClick = {
                            if (link is LinkState.Connected) vm.disconnect()
                            else if (onNeedBlePermission()) { vm.scan(); showDevices = true }
                        },
                    )
                },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(R.drawable.ic_launcher_foreground),
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                        )
                        Text("Beambox")
                    }
                },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { pad ->
        Column(
            // enableEdgeToEdge() opts the window out of automatic resizing, so
            // windowSoftInputMode=adjustResize does nothing on its own and the
            // keyboard covers the Dictate and edit controls. Inset explicitly.
            Modifier.padding(pad).fillMaxSize().imePadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusBanner(status) {
                if (link is LinkState.Connected) vm.disconnect()
                else if (onNeedBlePermission()) { vm.scan(); showDevices = true }
            }

            if (!ui.modelReady) {
                ModelPrompt(
                    ui.download,
                    settings.model,
                    onDownload = { download(settings.model) },
                    onCancel = vm::cancelDownload,
                )
            } else if (ui.liveModelMissing && settings.streaming) {
                ModelPrompt(
                    ui.downloads[settings.liveModel.id] ?: DownloadState.Absent,
                    settings.liveModel,
                    onDownload = { download(settings.liveModel) },
                    onCancel = vm::cancelDownload,
                    title = "Live preview needs the ${settings.liveModel.label} model",
                )
            }

            TranscriptArea(
                ui = ui,
                onChange = vm::setTranscript,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )

            EditRow(
                visible = ui.transcript.isNotEmpty() && ui.phase == Phase.IDLE,
                onDeleteWord = vm::deleteLastWord,
                onClear = vm::clearTranscript,
                typedOnHost = ui.typedChars > 0,
            )

            HintLine(ui, status)

            LevelBar(level = ui.level, active = ui.phase == Phase.RECORDING)

            ActionRow(
                ui = ui,
                canSend = status.canSend,
                onMic = { if (onNeedAudioPermission()) vm.toggleRecording() },
                onSend = { vm.send() },
                onCancelSend = vm::cancelSend,
            )
        }
    }

    if (showDevices) {
        DeviceSheet(
            devices = devices,
            state = link,
            onPick = { vm.connect(it.address); showDevices = false },
            onDismiss = { vm.stopScan(); showDevices = false },
        )
    }

}

@Composable
private fun StatusDot(tint: Color, pulsing: Boolean, onClick: () -> Unit) {
    val alpha = if (pulsing) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(
            initialValue = 0.35f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "pulseAlpha",
        ).value
    } else 1f
    val color by animateColorAsState(tint, label = "statusTint")

    IconButton(onClick = onClick) {
        Box(
            Modifier.size(16.dp).clip(CircleShape).alpha(alpha).background(color)
                .border(2.dp, Brand.Ink, CircleShape),
        )
    }
}

@Composable
private fun StatusBanner(status: Status, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = status.tint.copy(alpha = 0.12f)),
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(status.tint))
            Column(Modifier.weight(1f)) {
                Text(status.headline, style = MaterialTheme.typography.titleSmall)
                Text(
                    status.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TranscriptArea(ui: UiState, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    if (ui.phase == Phase.RECORDING) {
        // Read-only while speaking: the live pass rewrites the text every second,
        // so an editable field here would fight the user for the cursor.
        Card(modifier) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                if (ui.transcript.isNotBlank()) {
                    Text(ui.transcript, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(4.dp))
                }
                if (ui.partial.isNotBlank()) {
                    Text(
                        ui.partial,
                        style = MaterialTheme.typography.bodyLarge,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (ui.transcript.isBlank()) {
                    Text(
                        "Listening…",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (ui.livePreviewPaused) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Live preview paused — the full text is transcribed when you stop.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
    } else {
        OutlinedTextField(
            value = ui.transcript,
            onValueChange = onChange,
            modifier = modifier,
            label = { Text("Transcript") },
            placeholder = { Text("Tap Dictate and speak…") },
            textStyle = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun HintLine(ui: UiState, status: Status) {
    val text = when {
        // The live timer outranks any leftover status text while recording.
        ui.phase == Phase.RECORDING -> "%.0fs".format(ui.elapsedMs / 1000f)
        ui.statusLine.isNotBlank() -> ui.statusLine
        TranscriptText.hasContent(ui.transcript) && !status.canSend -> "Send is unavailable — see above."
        else -> " "
    }
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LevelBar(level: Float, active: Boolean) {
    val target by animateFloatAsState(
        if (active) level.coerceIn(0f, 1f) else 0f, label = "level",
    )
    LinearProgressIndicator(
        progress = { target },
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
    )
}

@Composable
private fun ActionRow(
    ui: UiState,
    canSend: Boolean,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onCancelSend: () -> Unit,
) {
    if (ui.phase == Phase.COUNTDOWN) {
        Button(
            onClick = onCancelSend,
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(bottom = 0.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ink),
        ) {
            Icon(Icons.Default.Close, null)
            Spacer(Modifier.width(8.dp))
            Text("Typing in ${ui.countdown}…  Tap to cancel")
        }
        Spacer(Modifier.height(24.dp))
        return
    }

    Row(
        Modifier.fillMaxWidth().padding(bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onMic,
            modifier = Modifier.weight(1f).height(64.dp),
            enabled = ui.phase == Phase.IDLE || ui.phase == Phase.RECORDING,
            colors = if (ui.phase == Phase.RECORDING)
                ButtonDefaults.buttonColors(containerColor = Red, contentColor = Color.White)
            else ButtonDefaults.buttonColors(),
        ) {
            when (ui.phase) {
                Phase.RECORDING -> {
                    Icon(Icons.Default.Stop, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Stop", maxLines = 1, softWrap = false)
                }
                Phase.TRANSCRIBING -> {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp)); Text("Transcribing")
                }
                else -> {
                    Icon(Icons.Default.Mic, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Dictate", maxLines = 1, softWrap = false)
                }
            }
        }

        Button(
            onClick = onSend,
            modifier = Modifier.height(64.dp),
            enabled = TranscriptText.hasContent(ui.transcript) && ui.phase == Phase.IDLE && canSend,
        ) {
            if (ui.phase == Phase.SENDING) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
            }
        }
    }
}

/** Text-editing controls, kept beside the transcript rather than the actions. */
@Composable
private fun EditRow(
    visible: Boolean,
    onDeleteWord: () -> Unit,
    onClear: () -> Unit,
    typedOnHost: Boolean,
) {
    if (!visible) { Spacer(Modifier.height(0.dp)); return }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HoldRepeatButton(
            enabled = true,
            onClick = onDeleteWord,
            contentDescription = "Delete last word",
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Backspace,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (typedOnHost) "Word · both" else "Word",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        // Clears this text box only; the computer keeps what it already has.
        TextButton(onClick = onClear) {
            Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Clear", maxLines = 1)
        }
    }
}

/**
 * Fires on tap, and repeats while held, accelerating.
 *
 * The repeat is driven from the button's own [MutableInteractionSource] rather
 * than a Modifier.pointerInput: Material's Button wraps its content in a
 * clickable that consumes pointer events before any modifier we pass can see
 * them, so a gesture detector attached from outside never fires at all.
 */
@Composable
private fun HoldRepeatButton(
    enabled: Boolean,
    onClick: () -> Unit,
    contentDescription: String,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    // Survives recomposition so the trailing tap after a hold is suppressed.
    val repeated = remember { mutableStateOf(false) }

    LaunchedEffect(interactions, enabled) {
        var repeatJob: Job? = null
        interactions.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    repeated.value = false
                    repeatJob?.cancel()
                    repeatJob = launch {
                        delay(450)
                        var interval = 220L
                        while (isActive) {
                            repeated.value = true
                            onClick()
                            delay(interval)
                            interval = maxOf(70L, interval - 30L)
                        }
                    }
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> repeatJob?.cancel()
            }
        }
    }

    FilledTonalButton(
        // Button fires onClick on release; after a hold the repeat loop has
        // already done the work, so swallow that final one.
        onClick = {
            if (!repeated.value) onClick()
            repeated.value = false
        },
        enabled = enabled,
        interactionSource = interactions,
        contentPadding = contentPadding,
        modifier = Modifier.semantics { this.contentDescription = contentDescription },
        content = content,
    )
}

@Composable
private fun ModelPrompt(
    download: DownloadState,
    model: WhisperModel,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    title: String = "${model.label} model not downloaded",
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(model.blurb, style = MaterialTheme.typography.bodySmall)
            when (download) {
                is DownloadState.Downloading -> {
                    val frac = if (download.total > 0) download.bytes.toFloat() / download.total else 0f
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                    Text("${(frac * 100).roundToInt()}%  ·  ${download.bytes / 1_000_000} MB")
                    TextButton(onClick = onCancel) { Text("Cancel download") }
                }
                is DownloadState.Failed -> {
                    Text(download.message, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onDownload) { Text("Retry") }
                }
                else -> Button(onClick = onDownload) { Text("Download model") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceSheet(
    devices: List<Discovered>,
    state: LinkState,
    onPick: (Discovered) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.padding(16.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Nearby bridges", style = MaterialTheme.typography.titleMedium)
            if (devices.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Searching… make sure the ESP32 is powered.")
                }
            }
            devices.forEach { d ->
                ListItem(
                    headlineContent = { Text(d.name) },
                    supportingContent = { Text("${d.address}  ·  ${d.rssi} dBm") },
                    leadingContent = { Icon(Icons.Default.Bluetooth, null) },
                    trailingContent = { Button(onClick = { onPick(d) }) { Text("Connect") } },
                    modifier = Modifier.clip(MaterialTheme.shapes.medium),
                )
            }
            if (state is LinkState.Error) {
                Text(state.message, color = MaterialTheme.colorScheme.error)
            }
            Text(
                "First connection asks you to pair. Enter the 6-digit passkey from your Beambox email (or UART at 115200 baud if you flashed it yourself).",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
