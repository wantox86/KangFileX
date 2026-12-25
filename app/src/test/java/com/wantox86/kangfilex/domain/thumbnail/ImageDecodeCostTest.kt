package com.wantox86.kangfilex.domain.thumbnail

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageDecodeCostTest {

    private val mib = 1024L * 1024
    private val budget = 480 * mib

    private fun decide(w: Int, h: Int, bpp: Double) = ImageDecodeLimits.decide(w, h, bpp, budget)

    @Test
    fun `foto kamera besar tetap di-decode`() {
        assertEquals(DecodeDecision.NORMAL, decide(4624, 2604, 0.0))
        assertEquals(DecodeDecision.HEAVY, decide(12000, 9000, 0.0)) // JPEG baseline 108MP
        assertEquals(DecodeDecision.HEAVY, decide(12032, 9024, 4.0)) // HEIC 108MP
        assertEquals(DecodeDecision.HEAVY, decide(12000, 9000, 3.0)) // JPEG progressive 108MP
        assertEquals(DecodeDecision.HEAVY, decide(20000, 20000, 0.0)) // JPEG baseline 400MP
    }

    @Test
    fun `berkas yang membuat proses dibunuh hanya ikon`() {
        listOf(
            decide(30000, 30000, 4.0), // PNG interlaced
            decide(60000, 60000, 4.0),
            decide(12000, 12000, 4.0),
            decide(20000, 20000, 4.0), // HEIC 400MP
            decide(20000, 20000, 3.0), // JPEG progressive 400MP
            decide(30000, 30000, 0.0), // streaming tapi 900MP
            decide(65535, 65535, 4.0), // tidak boleh overflow
            decide(0, 10, 0.0)
        ).forEachIndexed { i, d -> assertEquals("kasus $i", DecodeDecision.ICON_ONLY, d) }
    }

    @Test
    fun `tepat di batas`() {
        assertEquals(DecodeDecision.NORMAL, ImageDecodeLimits.decide(10, 10, 4.0, 400L))
        assertEquals(DecodeDecision.ICON_ONLY, ImageDecodeLimits.decide(10, 10, 4.0, 399L))
        assertEquals(DecodeDecision.NORMAL, decide(4096, 4096, 4.0)) // 64 MiB
        assertEquals(DecodeDecision.HEAVY, decide(4097, 4096, 4.0))
        assertEquals(DecodeDecision.NORMAL, decide(10000, 5000, 0.0))
        assertEquals(DecodeDecision.HEAVY, decide(10001, 5000, 0.0))
        assertEquals(DecodeDecision.HEAVY, decide(25000, 20000, 0.0))
        assertEquals(DecodeDecision.ICON_ONLY, decide(25001, 20000, 0.0))
    }

    @Test
    fun `anggaran mengikuti memori perangkat`() {
        assertEquals(480 * mib, ImageDecodeLimits.bufferBudget(8192 * mib, false))
        assertEquals(256 * mib, ImageDecodeLimits.bufferBudget(1024 * mib, false))
        assertEquals(96 * mib, ImageDecodeLimits.bufferBudget(8192 * mib, true))
    }

    private fun bytes(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

    private fun sniff(data: ByteArray) = ImageHeaderSniffer.bufferBytesPerPixel(data.inputStream())

    private fun png(depth: Int, interlace: Int) = bytes {
        write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        writeInt(13); writeBytes("IHDR"); writeInt(100); writeInt(100)
        write(byteArrayOf(depth.toByte(), 6, 0, 0, interlace.toByte()))
    }

    /** [sampling] per komponen; [scanComponents] = jumlah komponen di scan pertama. */
    private fun jpeg(sof: Int, sampling: List<Int>, scanComponents: Int) = bytes {
        writeShort(0xFFD8)
        writeShort(0xFFE1); writeShort(2 + 3); write(byteArrayOf(1, 2, 3)) // APP1 dilewati
        writeShort(0xFF00 or sof); writeShort(2 + 6 + sampling.size * 3)
        writeByte(8); writeShort(100); writeShort(100); writeByte(sampling.size)
        sampling.forEachIndexed { i, s -> writeByte(i + 1); writeByte(s); writeByte(0) }
        writeShort(0xFFDA); writeShort(2 + 1); writeByte(scanComponents)
    }

    @Test
    fun `PNG interlaced butuh buffer penuh`() {
        assertEquals(0.0, sniff(png(8, 0)), 0.0)
        assertEquals(4.0, sniff(png(8, 1)), 0.0)
        assertEquals(4.0, sniff(png(1, 1)), 0.0)
        assertEquals(8.0, sniff(png(16, 1)), 0.0)
    }

    @Test
    fun `JPEG baseline streaming, progressive dan multi-scan tidak`() {
        val yuv420 = listOf(0x22, 0x11, 0x11)
        assertEquals(0.0, sniff(jpeg(0xC0, yuv420, 3)), 0.0)
        assertEquals(3.0, sniff(jpeg(0xC2, yuv420, 3)), 0.0)
        assertEquals(6.0, sniff(jpeg(0xC2, listOf(0x11, 0x11, 0x11), 3)), 0.0)
        assertEquals(3.0, sniff(jpeg(0xC0, yuv420, 1)), 0.0)
        assertEquals(8.0, sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00)), 0.0)
    }

    @Test
    fun `FF 00 sebelum SOS tidak bisa menyembunyikan SOF progressive di balik SOF0 palsu`() {
        val yuv420 = listOf(0x22, 0x11, 0x11)
        val fake = jpeg(0xC0, yuv420, 3).drop(2).toByteArray()
        val real = jpeg(0xC2, yuv420, 3).drop(2).toByteArray()
        // Dibaca sebagai segmen ber-length, FF 00 akan melompati SOF2 asli lalu menemukan SOF0+SOS palsu.
        val crafted = bytes {
            writeShort(0xFFD8)
            writeShort(0xFF00); writeShort(2 + real.size); write(real)
            write(fake)
        }
        assertEquals(8.0, sniff(crafted), 0.0)
    }

    @Test
    fun `WebP lossy sederhana streaming, HEIC GIF dan sampah dianggap buffer penuh`() {
        fun riff(chunk: String) = bytes { writeBytes("RIFF"); writeInt(0); writeBytes("WEBP"); writeBytes(chunk) }
        assertEquals(0.0, sniff(riff("VP8 ")), 0.0)
        assertEquals(4.0, sniff(riff("VP8L")), 0.0)
        assertEquals(4.0, sniff(riff("VP8X")), 0.0)
        assertEquals(4.0, sniff(bytes { writeInt(24); writeBytes("ftypheic"); writeInt(0) }), 0.0)
        assertEquals(4.0, sniff("GIF89a-------------".toByteArray()), 0.0)
        assertEquals(4.0, sniff(ByteArray(3)), 0.0)
    }
}
