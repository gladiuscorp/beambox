package com.beambox.app.asr

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the packaged ONNX graph, feature extraction and decoder on real ARM hardware. */
@RunWith(AndroidJUnit4::class)
class MedAsrRuntimeTest {
    @Test
    fun bundledModelLoadsAndTranscribesSilence() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.assets.list("")!!.contains(WhisperModel.MEDASR.fileName))
        // Require the new decoder assets to load rather than silently falling back.
        MedAsrLanguageModel.fromAssets(context)
        MedAsrLexicon.fromAssets(context)
        val model = ModelStore(context).installBundledMedAsr().getOrThrow()
        MedAsrTranscriber(context).use { transcriber ->
            transcriber.load(model, threads = 2).getOrThrow()
            assertEquals("", transcriber.transcribe(FloatArray(32_000)).getOrThrow())
        }
    }
}
