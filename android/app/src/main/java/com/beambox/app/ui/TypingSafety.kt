package com.beambox.app.ui

import com.beambox.app.ble.HostLayout
import com.beambox.app.ble.HostOs
import com.beambox.app.ble.Proto

/**
 * Rules that keep typed text from doing something the user did not ask for:
 * submitting a form, pasting the clipboard, or losing characters silently.
 * Clinical Safety Mode turns every risky option off at once.
 */
object TypingSafety {
    /**
     * The text as the bridge should receive it. Every UTF-16 unit maps to exactly
     * one unit, so the app's typed counts and host erasing still line up.
     *
     * Line breaks of every kind (LF, CR, CRLF, VT, FF, NEL, U+2028/2029) are
     * treated alike:
     *  - [strict] (Clinical Safety Mode): a space. Shift+Enter submits some forms
     *    and moves focus in others, so no break key is ever pressed there.
     *  - [softBreaks]: Shift+Enter (firmware 4+), which adds a line without
     *    submitting a chat box; older firmware gets a space instead of Enter.
     *  - otherwise: a plain Enter.
     * Tab becomes a space in strict mode, so focus never jumps to another field.
     * Other control characters (including raw cursor and soft-break bytes) never
     * come from dictation and could steer the cursor, so they become spaces.
     */
    fun bridgeText(text: String, softBreaks: Boolean, firmwareVersion: Int?, strict: Boolean = false): String {
        val soft = (firmwareVersion ?: 0) >= Proto.SOFT_BREAK_MIN_FIRMWARE
        val lineBreak = when {
            strict -> ' '
            softBreaks -> if (soft) Proto.SOFT_BREAK else ' '
            else -> '\n'
        }
        val out = StringBuilder(text.length)
        for (i in text.indices) {
            val c = text[i]
            out.append(
                when {
                    // CRLF is one break: the CR becomes a space so only one key fires.
                    c == '\r' && i + 1 < text.length && text[i + 1] == '\n' -> ' '
                    isLineBreak(c) -> lineBreak
                    c == '\t' -> if (strict) ' ' else '\t'
                    c.code < 0x20 || c.code == 0x7F -> ' '
                    else -> c
                },
            )
        }
        return out.toString()
    }

    private fun isLineBreak(c: Char) =
        c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' ||
            c == '\u0085' || c == '\u2028' || c == '\u2029'

    /**
     * Characters the bridge would drop on this computer, so the app can warn before
     * typing instead of the text silently missing them. Mirrors firmware typer.cpp.
     */
    fun untypable(text: String, os: HostOs, layout: HostLayout): Set<String> {
        val out = linkedSetOf<String>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val bad = when {
                // bridgeText turns every control character into a key or a space.
                cp < 0x20 || cp == 0x7F || cp == 0x85 || cp == 0x2028 || cp == 0x2029 -> false
                cp in 0x20..0x7E -> layout == HostLayout.Uk && (cp == '\\'.code || cp == '|'.code)
                cp in TRANSLITERATED -> false
                os == HostOs.LINUX -> false            // Ctrl+Shift+U escape
                os == HostOs.WINDOWS -> cp > 0xFF      // Alt codes reach Latin-1 only
                else -> true                           // macOS has no escape
            }
            if (bad) out += String(Character.toChars(cp))
        }
        return out
    }

    private val TRANSLITERATED: Set<Int> = setOf(
        0x00A0, 0x00A3, 0x00A5, 0x00A9, 0x00AE, 0x00B7, 0x00BC, 0x00BD,
        0x00BE, 0x00C0, 0x00C1, 0x00C2, 0x00C3, 0x00C4, 0x00C5, 0x00C6,
        0x00C7, 0x00C8, 0x00C9, 0x00CA, 0x00CB, 0x00CC, 0x00CD, 0x00CE,
        0x00CF, 0x00D1, 0x00D2, 0x00D3, 0x00D4, 0x00D5, 0x00D6, 0x00D7,
        0x00D8, 0x00D9, 0x00DA, 0x00DB, 0x00DC, 0x00DE, 0x00DF, 0x00E0,
        0x00E1, 0x00E2, 0x00E3, 0x00E4, 0x00E5, 0x00E6, 0x00E7, 0x00E8,
        0x00E9, 0x00EA, 0x00EB, 0x00EC, 0x00ED, 0x00EE, 0x00EF, 0x00F0,
        0x00F1, 0x00F2, 0x00F3, 0x00F4, 0x00F5, 0x00F6, 0x00F7, 0x00F8,
        0x00F9, 0x00FA, 0x00FB, 0x00FC, 0x00FD, 0x00FE, 0x00FF, 0x0100,
        0x0101, 0x0102, 0x0103, 0x0104, 0x0105, 0x0106, 0x0107, 0x0108,
        0x0109, 0x010C, 0x010D, 0x0111, 0x0112, 0x0113, 0x0116, 0x0117,
        0x0118, 0x0119, 0x011A, 0x011B, 0x012A, 0x012B, 0x0141, 0x0142,
        0x0143, 0x0144, 0x0147, 0x0148, 0x014C, 0x014D, 0x0150, 0x0151,
        0x0152, 0x0153, 0x015A, 0x015B, 0x015E, 0x015F, 0x0160, 0x0161,
        0x016A, 0x016B, 0x016E, 0x016F, 0x0179, 0x017A, 0x017B, 0x017C,
        0x017D, 0x017E, 0x2007, 0x2009, 0x2013, 0x2014, 0x2015, 0x2018,
        0x2019, 0x201B, 0x201C, 0x201D, 0x201F, 0x2022, 0x2026, 0x202F,
        0x2032, 0x2033, 0x20AC, 0x2122, 0x2190, 0x2192, 0x2260, 0x2264,
        0x2265,
    )
}

/** What the bridge is actually told, after Clinical Safety Mode has had its say. */
val Settings.effectivePressEnter get() = pressEnter && !clinicalSafety
val Settings.effectivePasteChar get() = if (clinicalSafety) "" else pasteChar
val Settings.effectiveAutoSend get() = autoSend && !clinicalSafety
val Settings.effectiveSoftBreaks get() = softLineBreaks || clinicalSafety
