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

    @Test fun everyLineBreakFormIsOneSoftBreakAndLengthIsKept() {
        val src = "a\r\nb\rc\nd\u2028e\u000Bf"
        val out = TypingSafety.bridgeText(src, softBreaks = true, firmwareVersion = 4)
        assertEquals(src.length, out.length)
        assertEquals("a \u0015b\u0015c\u0015d\u0015e\u0015f", out)
        assertFalse(out.any { it == '\n' || it == '\r' })
    }

    @Test fun clinicalModeLeavesNoKeyThatCanSubmitOrMoveFocus() {
        // Reproduces the recheck: CRLF, bare CR and tab used to survive.
        val src = "name\r\nDOB\rnext\tfield\nend\u0011\u0015\u007F\u0000"
        val out = TypingSafety.bridgeText(src, softBreaks = true, firmwareVersion = 4, strict = true)
        assertEquals(src.length, out.length)
        assertTrue(out.none { it.code < 0x20 || it.code == 0x7F })
        assertEquals("name  DOB next field end    ", out)
    }

    @Test fun plainModeCollapsesCrlfToOneEnter() {
        val out = TypingSafety.bridgeText("a\r\nb", softBreaks = false, firmwareVersion = 4)
        assertEquals(1, out.count { it == '\n' })
        assertFalse('\r' in out)
    }

    @Test fun controlCharactersAreConvertedNotReportedUntypable() {
        assertTrue(TypingSafety.untypable("a\u007Fb\u000Bc\u2028d", HostOs.MAC, HostLayout.Us).isEmpty())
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
