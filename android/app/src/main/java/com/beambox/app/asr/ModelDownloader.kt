package com.beambox.app.asr

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Download state shared between the service doing the work and whatever UI
 * happens to be alive. Process-wide rather than ViewModel-scoped, so progress
 * survives the user leaving and re-entering the app.
 */
object ModelDownloader {

    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()

    /** Emits a model id each time one finishes, so listeners can load it. */
    private val _completed = MutableStateFlow<String?>(null)
    val completed: StateFlow<String?> = _completed.asStateFlow()

    fun stateOf(model: WhisperModel): DownloadState =
        _states.value[model.id] ?: DownloadState.Absent

    fun isBusy(): Boolean = _states.value.values.any { it is DownloadState.Downloading }

    internal fun publish(model: WhisperModel, state: DownloadState) {
        _states.value = _states.value + (model.id to state)
        if (state is DownloadState.Present) _completed.value = model.id
    }

    fun acknowledgeCompletion() { _completed.value = null }

    @Synchronized
    fun start(context: Context, model: WhisperModel) {
        if (stateOf(model) is DownloadState.Downloading) return
        if (isBusy()) {
            publish(model, DownloadState.Failed("Wait for the current model download to finish"))
            return
        }
        publish(model, DownloadState.Downloading(0, model.totalBytes))
        ContextCompat.startForegroundService(
            context,
            Intent(context, ModelDownloadService::class.java)
                .putExtra(ModelDownloadService.EXTRA_MODEL_ID, model.id),
        )
    }

    fun cancel(context: Context) {
        context.stopService(Intent(context, ModelDownloadService::class.java))
    }
}
