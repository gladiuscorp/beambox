package com.beambox.app.ui

import com.beambox.app.ble.HostLayout
import com.beambox.app.ble.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingSafetyTest {
    @Test fun spokenNewLinesBecomeShiftEnterOnNewFirmware() {
        assertEquals("a\u0015\u0015b", TypingSafety.bridgeText("a\n\nb", softBreaks = true, firmwareVersion = 4))
    }

    @Test fun oldFirmwareGetsSpacesNotEnter() {
        val out = TypingSafety.bridgeText("a\nb", softBreaks = true, firmwareVersion = 3)
        assertEquals("a b", out)
        assertEquals("a\nb".length, out.length)
    }

    @Test fun softBreaksOffKeepsEnter() {
        assertEquals("a\nb", TypingSafety.bridgeText("a\nb", softBreaks = false, firmwareVersion = 4))
    }

    @Test fun ukLayoutFlagsBackslashAndPipe() {
        assertEquals(setOf("\\", "|"), TypingSafety.untypable("a\\b|c @", HostOs.WINDOWS, HostLayout.Uk))
        assertTrue(TypingSafety.untypable("a\\b|c", HostOs.WINDOWS, HostLayout.Us).isEmpty())
    }

    @Test fun macCannotTypeUnmappedUnicode() {
        assertEquals(setOf("Ω"), TypingSafety.untypable("café — 5 µ Ω", HostOs.MAC, HostLayout.Us) - setOf("µ"))
        assertTrue(TypingSafety.untypable("Ω", HostOs.LINUX, HostLayout.Us).isEmpty())
        assertTrue(TypingSafety.untypable("é", HostOs.WINDOWS, HostLayout.Us).isEmpty())
    }

    @Test fun clinicalModeOverridesRiskyOptions() {
        val s = Settings(pressEnter = true, autoSend = true, pasteChar = "@", softLineBreaks = false, clinicalSafety = true)
        assertFalse(s.effectivePressEnter)
        assertFalse(s.effectiveAutoSend)
        assertEquals("", s.effectivePasteChar)
        assertTrue(s.effectiveSoftBreaks)
    }
}
