package com.beambox.app.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private data class TutorialPage(val icon: ImageVector, val title: String, val body: String)

private val pages = listOf(
    TutorialPage(
        Icons.Default.Keyboard,
        "Type with your voice",
        "Beambox turns what you say into text and types it into your computer, " +
            "wherever your cursor is. Speech is recognized on this phone; your voice " +
            "is never uploaded.",
    ),
    TutorialPage(
        Icons.Default.Usb,
        "You need a Beambox bridge",
        "The bridge is a small USB board that plugs into your computer and acts as a " +
            "keyboard. It works with any app and needs no software on the computer. " +
            "Use the port labelled USB, not UART.",
    ),
    TutorialPage(
        Icons.Default.Download,
        "Download a speech model",
        "Open Settings and pick a model. Small English (190 MB) is a good start; " +
            "larger models are more accurate but slower. Use Wi-Fi — the download " +
            "keeps going if you leave the app.",
    ),
    TutorialPage(
        Icons.Default.Bluetooth,
        "Pair the bridge",
        "Tap the connection chip at the top, choose your bridge, and enter its " +
            "six-digit passkey. To see it, plug the bridge's COM port into a computer, open " +
            "the web installer's Logs & Console and press BOOT. After that it reconnects " +
            "by itself. The chip reads " +
            "Ready when the bridge is paired and plugged into a computer.",
    ),
    TutorialPage(
        Icons.Default.Mic,
        "Dictate and send",
        "Tap Dictate, speak, then tap Stop. Fix anything you like, then tap Send. " +
            "Say \"period\", \"comma\" or \"new line\" for punctuation. Always read the " +
            "text before you send it.",
    ),
)

/** Shown once on a fresh install, and again from Settings on request. */
@Composable
fun TutorialScreen(onDone: () -> Unit) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    val page = pages[index]
    val last = index == pages.lastIndex
    BackHandler(enabled = index > 0) { index-- }

    // MainActivity keeps dark status-bar icons for the tomato top bar, which
    // this full-screen tutorial does not show. Flip them in dark mode.
    val view = LocalView.current
    val dark = isSystemInDarkTheme()
    DisposableEffect(view, dark) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (dark) controller?.isAppearanceLightStatusBars = false
        onDispose {
            if (dark) controller?.isAppearanceLightStatusBars = true
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (!last) TextButton(onClick = onDone) { Text("Skip") }
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.size(96.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    page.icon,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.height(32.dp))
            Text(page.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            Text(
                page.body,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pages.indices.forEach { i ->
                    Box(
                        Modifier.size(8.dp).clip(CircleShape).background(
                            if (i == index) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant,
                        ),
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { index-- }, enabled = index > 0) { Text("Back") }
                Button(onClick = { if (last) onDone() else index++ }) {
                    Text(if (last) "Get started" else "Next")
                }
            }
        }
    }
}
