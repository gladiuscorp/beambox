package com.beambox.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp

/**
 * Google's Health AI Developer Foundations terms (s3.1) require anyone who
 * passes MedASR on to give recipients the terms, bind them to the s3.2 use
 * restrictions, and say the files were modified. Accepting here is what lets
 * the store edition download the model.
 */
object HaiDef {
    const val TERMS_URL = "https://developers.google.com/health-ai-developer-foundations/terms"
    const val PROHIBITED_USE_URL =
        "https://developers.google.com/health-ai-developer-foundations/prohibited-use-policy"

    /** The notice s3.1(5) requires with every distribution. Also served as NOTICE.txt. */
    const val NOTICE =
        "HAI-DEF is provided under and subject to the Health AI Developer Foundations " +
            "Terms of Use found at $TERMS_URL"

    /** s3.1(4): prominent notice that the distributed files were changed. */
    const val MODIFIED =
        "Beambox modified MedASR: it was converted to ONNX, quantized to int8, and its " +
            "output changed to the eight most likely pieces per frame. The lexicon and " +
            "language model files were built by Beambox from MedASR's 6-gram model."

    const val REVIEW_TRANSCRIPTS =
        "Transcripts can contain errors. Always review them; they are not a substitute " +
            "for clinical judgment."
}

@Composable
fun MedAsrTermsDialog(onAccept: () -> Unit, onDismiss: () -> Unit) {
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("MedASR terms") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "MedASR is a speech model made by Google. It is not made or endorsed " +
                        "by Google for Beambox. Downloading it means you agree to Google's " +
                        "Health AI Developer Foundations Terms of Use, including its " +
                        "Prohibited Use Policy, which apply to your use of the model.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "In particular, you may not use it in a way that is illegal, that " +
                        "practises medicine without a license, or that makes automated " +
                        "decisions about anyone's health care.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(HaiDef.REVIEW_TRANSCRIPTS, style = MaterialTheme.typography.bodyMedium)
                Text(HaiDef.MODIFIED, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { uri.openUri(HaiDef.TERMS_URL) }) { Text("Read the terms") }
                TextButton(onClick = { uri.openUri(HaiDef.PROHIBITED_USE_URL) }) {
                    Text("Read the Prohibited Use Policy")
                }
            }
        },
        confirmButton = { TextButton(onClick = onAccept) { Text("Agree and download") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Third-party notices: model licenses that require attribution or a notice. */
@Composable
fun LicensesSection() {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Licenses", style = MaterialTheme.typography.titleSmall)
        listOf(
            "whisper.cpp and OpenAI Whisper models — MIT License.",
            "ONNX Runtime — MIT License. Silero VAD — MIT License.",
            "NVIDIA Parakeet TDT 0.6B v2 — CC BY 4.0, by NVIDIA. Converted to ONNX " +
                "and quantized by istupakov.",
            "Google MedASR — ${HaiDef.NOTICE}. ${HaiDef.MODIFIED}",
        ).forEach {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
