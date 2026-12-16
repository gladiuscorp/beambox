package com.beambox.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelImportTest {
    @get:Rule val tmp = TemporaryFolder()

    /** MedASR's tokenizer as exported locally (gitignored, so the test skips without it). */
    private val tokenizer = File("../../models/google-medasr/tokenizer.json")

    @Test fun unknownFileIsRefusedAndLeavesNothingBehind() {
        val dir = tmp.newFolder("models")
        val report = importModelFiles(dir, listOf("notes.txt" to { "hello".byteInputStream() })) { false }
        assertEquals(listOf("notes.txt"), report.unrecognised)
        assertTrue(report.completed.isEmpty())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun fileIsRecognisedByContentNotNameAndReportsWhatIsMissing() {
        assumeTrue(tokenizer.isFile)
        val dir = tmp.newFolder("models")
        // A browser download renamed it; the content still identifies it.
        val report = importModelFiles(dir, listOf("tokenizer (1).json" to { tokenizer.inputStream() })) { false }
        assertTrue(report.unrecognised.isEmpty())
        assertTrue(File(dir, "medasr-tokenizer.json").isFile)
        val missing = report.incomplete.getValue(WhisperModel.MEDASR)
        assertEquals(listOf("medasr-int8-topk.onnx", "medasr-lexicon.bin", "medasr-lm.bin"), missing)
        assertFalse(dir.list()!!.any { it.endsWith(".part") })
    }

    @Test fun unreadableSourceIsReportedNotThrown() {
        val dir = tmp.newFolder("models")
        val report = importModelFiles(dir, listOf("gone.onnx" to { null })) { false }
        assertEquals(listOf("gone.onnx"), report.unrecognised)
    }
}
