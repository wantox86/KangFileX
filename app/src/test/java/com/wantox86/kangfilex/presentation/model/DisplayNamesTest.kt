package com.wantox86.kangfilex.presentation.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayNamesTest {

    @Test
    fun safe_stripsRloExtensionSpoofing() {
        val spoofed = "evil\u202Efdp.exe"
        assertEquals("evilfdp.exe", DisplayNames.safe(spoofed))
    }

    @Test
    fun safe_stripsAllBidiEmbeddingAndOverrideCodes() {
        val codes = listOf('\u202A', '\u202B', '\u202C', '\u202D', '\u202E')
        for (ch in codes) {
            val input = "awal${ch}akhir.txt"
            assertEquals("Kode U+${ch.code.toString(16).uppercase()} harus dibuang", "awalakhir.txt", DisplayNames.safe(input))
        }
    }

    @Test
    fun safe_stripsAllBidiIsolateCodes() {
        val codes = listOf('\u2066', '\u2067', '\u2068', '\u2069')
        for (ch in codes) {
            val input = "awal${ch}akhir.txt"
            assertEquals("Kode U+${ch.code.toString(16).uppercase()} harus dibuang", "awalakhir.txt", DisplayNames.safe(input))
        }
    }

    @Test
    fun safe_stripsDirectionalMarksLrmRlmAlm() {
        val codes = listOf('\u200E', '\u200F', '\u061C')
        for (ch in codes) {
            val input = "berkas${ch}uji.pdf"
            assertEquals("Kode U+${ch.code.toString(16).uppercase()} harus dibuang", "berkasuji.pdf", DisplayNames.safe(input))
        }
    }

    @Test
    fun safe_returnsSameInstanceWhenClean() {
        val clean = "laporan akhir.pdf"
        val result = DisplayNames.safe(clean)
        assertSame(clean, result)

        val padded = "  laporan akhir.pdf  "
        assertSame(padded, DisplayNames.safe(padded))
    }

    @Test
    fun safe_preservesEmojiZwjZwnjAndVariationSelector() {
        // Keluarga: U+1F468 ZWJ U+1F469 ZWJ U+1F467
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertSame(family, DisplayNames.safe(family))
        assertEquals(family, DisplayNames.safe(family))

        // Hati dengan VS16 (U+2764 U+FE0F)
        val heart = "\u2764\uFE0F"
        assertSame(heart, DisplayNames.safe(heart))
        assertEquals(heart, DisplayNames.safe(heart))

        // Bendera (Regional Indicator Symbols: ID)
        val flag = "\uD83C\uDDEE\uD83C\uDDE9"
        assertSame(flag, DisplayNames.safe(flag))
        assertEquals(flag, DisplayNames.safe(flag))

        // ZWNJ (U+200C) tetap utuh
        val withZwnj = "kata\u200Ckata.txt"
        assertSame(withZwnj, DisplayNames.safe(withZwnj))

        // Emoji ZWJ tetap utuh walau ada override di string yang sama
        val mixed = "\u202E$family$heart.png"
        assertEquals("$family$heart.png", DisplayNames.safe(mixed))
    }

    @Test
    fun safe_preservesNativeArabicAndHebrewText() {
        val arabic = "\u0645\u0631\u062D\u0628\u0627.txt"
        assertSame(arabic, DisplayNames.safe(arabic))
        assertEquals(arabic, DisplayNames.safe(arabic))

        val hebrew = "\u05E9\u05DC\u05D5\u05DD.txt"
        assertSame(hebrew, DisplayNames.safe(hebrew))
        assertEquals(hebrew, DisplayNames.safe(hebrew))

        // Hanya karakter kontrol bidi yang dibuang, huruf RTL tetap utuh
        val arabicWithControls = "\u061C\u0645\u0631\u062D\u0628\u0627\u202E.txt"
        assertEquals(arabic, DisplayNames.safe(arabicWithControls))
    }

    @Test
    fun safe_handlesEmptyString() {
        val empty = ""
        assertSame(empty, DisplayNames.safe(empty))
        assertEquals("", DisplayNames.safe(empty))
    }

    @Test
    fun safe_handlesLongNameWithScatteredOverridesFast() {
        val sb = StringBuilder(5_000)
        repeat(100) {
            sb.append('\u202E')
            repeat(49) { sb.append('a') }
        }
        val input = sb.toString()
        assertEquals(5_000, input.length)

        val startNanos = System.nanoTime()
        val result = DisplayNames.safe(input)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        assertEquals(4_900, result.length)
        assertFalse(result.contains('\u202E'))
        assertEquals("a".repeat(4_900), result)
        assertTrue("Sanitasi 5.000 karakter harus cepat (aktual: ${elapsedMs}ms)", elapsedMs < 500L)
    }

    @Test
    fun markBidiControls_replacesOneToOneAndKeepsLength() {
        val input = "foto\u202Egpj.exe"
        val marked = DisplayNames.markBidiControls(input)

        assertEquals("foto${DisplayNames.BIDI_MARKER}gpj.exe", marked)
        assertEquals(input.length, marked.length)
        assertTrue(DisplayNames.hasBidiControls(input))
    }

    @Test
    fun markBidiControls_leavesOrdinaryAndRtlNamesUntouched() {
        val input = "\u05E9\u05DC\u05D5\u05DD \u200D.txt"

        assertEquals(input, DisplayNames.markBidiControls(input))
        assertFalse(DisplayNames.hasBidiControls(input))
    }
}
