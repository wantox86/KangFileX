package com.wantox86.kangfilex.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostNamesTest {

    @Test
    fun pureAsciiHostReturnedUnchangedAfterTrim() {
        assertEquals("ftp.example.com", HostNames.toAscii("ftp.example.com"))
        assertEquals("FTP.Example.Com", HostNames.toAscii("  FTP.Example.Com  "))
        assertEquals("localhost", HostNames.toAscii("localhost"))
        assertTrue(HostNames.isValid("ftp.example.com"))
    }

    @Test
    fun ipv4AndIpv6LiteralsReturnedUnchanged() {
        assertEquals("192.168.1.10", HostNames.toAscii("192.168.1.10"))
        assertEquals("127.0.0.1", HostNames.toAscii("  127.0.0.1 "))
        assertEquals("::1", HostNames.toAscii("::1"))
        assertEquals("[::1]", HostNames.toAscii("[::1]"))
        assertEquals("[2001:db8::1]", HostNames.toAscii("  [2001:db8::1]  "))
        assertTrue(HostNames.isValid("[::1]"))
    }

    @Test
    fun unicodeIdnHostsConvertedToAcePunycode() {
        assertEquals("xn--bro-hoa.example", HostNames.toAscii("büro.example"))
        assertEquals("xn--bro-hoa.example", HostNames.toAscii("  büro.example  "))
        assertEquals("xn--r8jz45g.jp", HostNames.toAscii("例え.jp"))
        assertTrue(HostNames.isValid("büro.example"))
        assertTrue(HostNames.isValid("例え.jp"))
    }

    @Test
    fun emptyOrBlankHostReturnsNull() {
        assertNull(HostNames.toAscii(""))
        assertNull(HostNames.toAscii("   "))
        assertNull(HostNames.toAscii("\t\r\n"))
        assertFalse(HostNames.isValid(""))
        assertFalse(HostNames.isValid("   "))
    }

    @Test
    fun rejectsLabelsLongerThan63OrTotalLongerThan253() {
        val label63 = "a".repeat(63)
        assertEquals("$label63.example", HostNames.toAscii("$label63.example"))

        val label64 = "a".repeat(64)
        assertNull(HostNames.toAscii("$label64.example"))
        assertFalse(HostNames.isValid("$label64.example"))

        val unicodeLongLabel = "ü".repeat(60) + ".example"
        assertNull(HostNames.toAscii(unicodeLongLabel))

        val total254 = listOf(
            "a".repeat(60),
            "b".repeat(60),
            "c".repeat(60),
            "d".repeat(60),
            "e".repeat(10)
        ).joinToString(".")
        assertTrue(total254.length > 253)
        assertNull(HostNames.toAscii(total254))
    }

    @Test
    fun rejectsForbiddenCharacters() {
        assertNull(HostNames.toAscii("foo bar.example"))
        assertNull(HostNames.toAscii("http://example.com"))
        assertNull(HostNames.toAscii("example.com/path"))
        assertNull(HostNames.toAscii("user@example.com"))
        assertNull(HostNames.toAscii("example.com\u0000.evil"))
        assertNull(HostNames.toAscii("example.com\u0000"))
        assertNull(HostNames.toAscii("foo\nbar.example"))
        assertNull(HostNames.toAscii("foo\u0007bar.example"))
        assertNull(HostNames.toAscii("büro.example/path"))
        assertNull(HostNames.toAscii("user@büro.example"))
        assertFalse(HostNames.isValid("user@example.com"))
    }

    @Test
    fun doesNotCrashOnMalformedOrWeirdInputs() {
        val weirdInputs = listOf(
            "\u0000",
            "\uD800",
            "ü".repeat(300),
            "büro..example",
            "-.büro.example",
            "büro.\u0000.example",
            ".".repeat(300)
        )
        for (input in weirdInputs) {
            // Tidak boleh melempar exception apa pun; cukup kembalikan nilai atau null.
            HostNames.toAscii(input)
        }
    }

    @Test
    fun rejectsUnassignedUnicodeCodePoints() {
        // U+0378 adalah code point Unicode yang belum ter-assign.
        val hostWithUnassigned = "a\u0378.example.com"
        assertNull(HostNames.toAscii(hostWithUnassigned))
        assertFalse(HostNames.isValid(hostWithUnassigned))
    }
}
