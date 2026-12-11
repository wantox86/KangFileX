package com.wantox86.kangfilex.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FormattersTest {

    private val KiB = 1024L
    private val MiB = KiB * 1024
    private val GiB = MiB * 1024
    private val TiB = GiB * 1024

    @Test
    fun smallSizes() {
        assertEquals("0 B", Formatters.formatFileSize(0))
        assertEquals("0 B", Formatters.formatFileSize(-1))
        assertEquals("1023 B", Formatters.formatFileSize(1023))
        assertEquals("1.0 KB", Formatters.formatFileSize(1024))
        assertEquals("1.5 KB", Formatters.formatFileSize(1536))
        assertEquals("1.0 MB", Formatters.formatFileSize(MiB))
    }

    @Test
    fun sizesAroundTwoAndFourGiBBoundariesAreNotTruncatedOrWrapped() {
        assertEquals("2.0 GB", Formatters.formatFileSize(Int.MAX_VALUE.toLong()))           // 2^31 - 1
        assertEquals("2.0 GB", Formatters.formatFileSize(Int.MAX_VALUE.toLong() + 1))       // 2^31
        assertEquals("2.0 GB", Formatters.formatFileSize(2 * GiB + 1))
        assertEquals("1.9 GB", Formatters.formatFileSize((1.9 * GiB).toLong()))
        assertEquals("2.0 GB", Formatters.formatFileSize((1.99 * GiB).toLong())) // format 1 desimal: 1.99 -> 2.0
        assertEquals("1.9 GB", Formatters.formatFileSize((1.94 * GiB).toLong()))
        assertEquals("4.0 GB", Formatters.formatFileSize(4 * GiB - 1))                      // di bawah 2^32
        assertEquals("4.0 GB", Formatters.formatFileSize(4 * GiB))                          // 2^32
        assertEquals("4.5 GB", Formatters.formatFileSize(4 * GiB + GiB / 2))
        assertEquals("4.5 GB", Formatters.formatFileSize((4.5 * GiB).toLong()))
        assertEquals("100 GB", Formatters.formatFileSize(100 * GiB))
        assertEquals("1.0 TB", Formatters.formatFileSize(TiB))
    }

    @Test
    fun roundingNeverShows1024OfAUnit() {
        assertEquals("1.0 GB", Formatters.formatFileSize(GiB - 1))
        assertEquals("1.0 MB", Formatters.formatFileSize(MiB - 1))
        assertEquals("1.0 MB", Formatters.formatFileSize(KiB * KiB - 1))
        assertEquals("1023 KB", Formatters.formatFileSize(1023 * KiB))
        assertEquals("1.0 TB", Formatters.formatFileSize(TiB - 1))
    }

    @Test
    fun extremeValuesDoNotThrow() {
        assertEquals("8.0 EB", Formatters.formatFileSize(Long.MAX_VALUE))
        assertEquals("1.0 EB", Formatters.formatFileSize(1L shl 60))
    }
}
