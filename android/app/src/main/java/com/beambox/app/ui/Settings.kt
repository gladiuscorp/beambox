package com.beambox.app.ui

import com.beambox.app.BuildConfig
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.beambox.app.asr.WhisperModel
import com.beambox.app.ble.HostLayout
import com.beambox.app.ble.HostOs
import com.beambox.app.ble.OutputTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("beambox")

data class Settings(
    // This build includes MedASR specifically for offline medical dictation;
    // select it immediately on a fresh install instead of asking the user to
    // discover it after the bundled model has already been copied.
    val model: WhisperModel =
        if (BuildConfig.MEDASR) WhisperModel.MEDASR else defaultFinalModel("en"),
    val language: String = "en",
    val beamSize: Int = 1,
    val hostOs: HostOs = HostOs.MAC,
    val keyDelayMs: Int = 6,
    val pressEnter: Boolean = false,
    val autoSend: Boolean = false,
    val outputTarget: OutputTarget = OutputTarget.Usb,
    /** Character emitted as a paste rather than typed. Empty disables. */
    val pasteChar: String = "",
    val hostLayout: HostLayout = HostLayout.Us,
    /** Seconds of silence that end a dictation and send it. 0 disables. */
    val silenceStopSeconds: Int = 0,
    val streaming: Boolean = true,
    val liveModel: WhisperModel = WhisperModel.BASE_EN,
    val liveBeamSize: Int = 3,
    val sendDelaySeconds: Int = 0,
    val vocabulary: String = "",
    /** Fixes for words the recognizer keeps getting wrong, applied to every transcription. */
    val corrections: List<Correction> = emptyList(),
    /** Turn words/MedASR markers such as "period" into their typed symbols. */
    val spokenPunctuation: Boolean = true,
    val lastDevice: String = "",
    /** Accepted Google's HAI-DEF terms, required before MedASR is downloaded. */
    val medAsrTermsAccepted: Boolean = false,
    /**
     * First-launch tutorial finished or skipped. Defaults to true so it never
     * flashes before the saved value has loaded.
     */
    val tutorialDone: Boolean = true,
    /**
     * One switch for dictating confidential text: confirm every send and show where it
     * goes, never press Enter or paste the clipboard, never erase on the computer, and
     * warn about characters the bridge cannot type.
     */
    val clinicalSafety: Boolean = false,
    /** Spoken new lines become Shift+Enter, which does not submit forms or chats. */
    val softLineBreaks: Boolean = true,
    /** Keep unsent text on the phone so a crash does not lose it. Sent text is never kept. */
    val keepDrafts: Boolean = true,
) {
    /** Keep English-only weights from being selected for another language. */
    fun withLanguage(code: String): Settings = copy(
        language = code,
        model = model.takeIf { it.supportsLanguage(code) && it.supportsFinal }
            ?: defaultFinalModel(code),
        liveModel = liveModel.takeIf { it.supportsLanguage(code) && it.supportsLive }
            ?: defaultLiveModel(code),
    )
}

private fun defaultFinalModel(language: String) =
    if (language == "en") WhisperModel.SMALL_EN else WhisperModel.SMALL

private fun defaultLiveModel(language: String) =
    if (language == "en") WhisperModel.BASE_EN else WhisperModel.BASE

class SettingsStore(private val context: Context) {

    private val hasBundledMedAsr: Boolean by lazy {
        runCatching { context.assets.list("")?.contains(WhisperModel.MEDASR.fileName) == true }
            .getOrDefault(false)
    }

    private object K {
        val model = stringPreferencesKey("model")
        val language = stringPreferencesKey("language")
        val beam = intPreferencesKey("beam")
        val os = stringPreferencesKey("host_os")
        val delay = intPreferencesKey("key_delay")
        val enter = booleanPreferencesKey("press_enter")
        val autoSend = booleanPreferencesKey("auto_send")
        val target = stringPreferencesKey("output_target")
        val pasteChar = stringPreferencesKey("paste_char")
        val layout = stringPreferencesKey("host_layout")
        val silenceStop = intPreferencesKey("silence_stop")
        val streaming = booleanPreferencesKey("streaming")
        val liveModel = stringPreferencesKey("live_model")
        val liveBeam = intPreferencesKey("live_beam")
        val schema = intPreferencesKey("schema")
        val sendDelay = intPreferencesKey("send_delay")
        val vocab = stringPreferencesKey("vocabulary")
        val corrections = stringPreferencesKey("corrections")
        val spokenPunctuation = booleanPreferencesKey("spoken_punctuation")
        val device = stringPreferencesKey("last_device")
        val medAsrTerms = booleanPreferencesKey("medasr_terms_accepted")
        val tutorialDone = booleanPreferencesKey("tutorial_done")
        val clinicalSafety = booleanPreferencesKey("clinical_safety")
        val softLineBreaks = booleanPreferencesKey("soft_line_breaks")
        val keepDrafts = booleanPreferencesKey("keep_drafts")
    }

    val flow: Flow<Settings> = context.dataStore.data.map { p ->
        val language = p[K.language] ?: "en"
        val finalModel = WhisperModel.entries
            .firstOrNull {
                it.id == p[K.model] && it.supportsFinal && it.supportsLanguage(language) &&
                    (it != WhisperModel.MEDASR || hasBundledMedAsr || it.downloadable)
            }
            ?: if (p[K.model] == null && language == "en" && hasBundledMedAsr) {
                WhisperModel.MEDASR
            } else {
                defaultFinalModel(language)
            }
        val previewModel = WhisperModel.entries
            .firstOrNull {
                it.id == p[K.liveModel] && it.supportsLive && it.supportsLanguage(language)
            }
            ?: defaultLiveModel(language)
        Settings(
            model = finalModel,
            language = language,
            beamSize = p[K.beam] ?: 1,
            hostOs = HostOs.entries.firstOrNull { it.name == p[K.os] } ?: HostOs.MAC,
            keyDelayMs = p[K.delay] ?: 6,
            pressEnter = p[K.enter] ?: false,
            autoSend = p[K.autoSend] ?: false,
            outputTarget = OutputTarget.entries.firstOrNull { it.name == p[K.target] }
                ?: OutputTarget.Usb,
            pasteChar = p[K.pasteChar] ?: "",
            hostLayout = HostLayout.entries.firstOrNull { it.name == p[K.layout] }
                ?: HostLayout.Us,
            silenceStopSeconds = p[K.silenceStop] ?: 0,
            streaming = p[K.streaming] ?: true,
            liveModel = previewModel,
            liveBeamSize = (p[K.liveBeam] ?: 3).let { if (it > 1) 3 else 1 },
            sendDelaySeconds = p[K.sendDelay] ?: 0,
            vocabulary = p[K.vocab] ?: "",
            corrections = Corrections.decode(p[K.corrections] ?: ""),
            spokenPunctuation = p[K.spokenPunctuation] ?: true,
            lastDevice = p[K.device] ?: "",
            medAsrTermsAccepted = p[K.medAsrTerms] ?: false,
            tutorialDone = p[K.tutorialDone] ?: false,
            clinicalSafety = p[K.clinicalSafety] ?: false,
            softLineBreaks = p[K.softLineBreaks] ?: true,
            keepDrafts = p[K.keepDrafts] ?: true,
        )
    }

    /**
     * Beam search defaulted to 5 in an early build, which made the final pass
     * several times slower for little accuracy gain. Reset it once for anyone
     * carrying that value forward; explicit later changes are preserved.
     */
    suspend fun migrate() {
        context.dataStore.edit { p ->
            // A missing schema means nothing has ever been saved: a fresh install.
            val existingInstall = p[K.schema] != null
            if ((p[K.schema] ?: 0) < 1) {
                if (p[K.beam] == 5) p[K.beam] = 1
                p[K.schema] = 1
            }
            if ((p[K.schema] ?: 0) < 2) {
                // Retire the old default that could stop during quiet speech.
                // Other explicitly chosen durations remain available.
                if (p[K.silenceStop] == 5) p[K.silenceStop] = 0
                p[K.schema] = 2
            }
            if ((p[K.schema] ?: 0) < 3) {
                p[K.schema] = 3
            }
            if ((p[K.schema] ?: 0) < 4) {
                // The tutorial is for new users; a phone already set up skips it.
                if (existingInstall && p[K.tutorialDone] == null) p[K.tutorialDone] = true
                p[K.schema] = 4
            }
        }
    }

    suspend fun update(s: Settings) {
        context.dataStore.edit { p ->
            p[K.model] = s.model.id
            p[K.language] = s.language
            p[K.beam] = s.beamSize
            p[K.os] = s.hostOs.name
            p[K.delay] = s.keyDelayMs
            p[K.enter] = s.pressEnter
            p[K.autoSend] = s.autoSend
            p[K.target] = s.outputTarget.name
            p[K.pasteChar] = s.pasteChar
            p[K.layout] = s.hostLayout.name
            p[K.silenceStop] = s.silenceStopSeconds
            p[K.streaming] = s.streaming
            p[K.liveModel] = s.liveModel.id
            p[K.liveBeam] = s.liveBeamSize
            p[K.sendDelay] = s.sendDelaySeconds
            p[K.vocab] = s.vocabulary
            p[K.corrections] = Corrections.encode(s.corrections)
            p[K.spokenPunctuation] = s.spokenPunctuation
            p[K.device] = s.lastDevice
            p[K.medAsrTerms] = s.medAsrTermsAccepted
            p[K.tutorialDone] = s.tutorialDone
            p[K.clinicalSafety] = s.clinicalSafety
            p[K.softLineBreaks] = s.softLineBreaks
            p[K.keepDrafts] = s.keepDrafts
        }
    }
}
