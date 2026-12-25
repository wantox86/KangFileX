package com.wantox86.kangfilex.domain.thumbnail

import java.io.EOFException

/**
 * [width]/[height] = dimensi tersimpan dari marker SOF (0 = tidak ditemukan dalam batas baca header).
 * [orientation] = tag EXIF 1..8, `null` bila tidak ada. [thumbnail] = JPEG bawaan EXIF (IFD1).
 */
class JpegInfo(val width: Int, val height: Int, val orientation: Int?, val thumbnail: ByteArray?) {
    private val swapsAxes: Boolean get() = orientation != null && orientation >= 5

    val displayWidth: Int get() = if (swapsAxes) height else width
    val displayHeight: Int get() = if (swapsAxes) width else height
}

/** Parser header JPEG/EXIF untuk data jaringan tidak tepercaya: semua offset dan panjang diperiksa. */
object JpegExifParser {
    /** Segmen sesudah posisi ini tidak ditelusuri lagi. */
    const val MAX_HEADER_BYTES = 512L * 1024
    private const val MAX_SEGMENTS = 200
    private const val MAX_IFD_ENTRIES = 512
    private const val EXIF_HEADER = 6

    private class Exif(val orientation: Int?, val thumbnail: ByteArray?)

    /** @return `null` bila bukan JPEG. Header rusak/terpotong menghasilkan info parsial, bukan exception. */
    fun parse(bytes: RemoteBytes): JpegInfo? {
        if (bytes.size < 4) return null
        val start = bytes.read(0, 2)
        if (u8(start, 0) != 0xFF || u8(start, 1) != 0xD8) return null
        var exif: Exif? = null
        var width = 0
        var height = 0
        var position = 2L
        var segments = 0
        try {
            while (segments++ < MAX_SEGMENTS && position < MAX_HEADER_BYTES) {
                val head = bytes.read(position, 2)
                if (u8(head, 0) != 0xFF) break
                val marker = u8(head, 1)
                if (marker == 0xFF) {
                    position++
                    continue
                }
                if (marker == 0x01 || marker in 0xD0..0xD8) {
                    position += 2
                    continue
                }
                if (marker == 0xD9 || marker == 0xDA) break
                val length = u16(bytes.read(position + 2, 2), 0, false)
                if (length < 2) break
                val payload = position + 4
                val payloadLength = length - 2
                if (marker == 0xE1 && exif == null && payloadLength > EXIF_HEADER + 8) {
                    val name = bytes.read(payload, EXIF_HEADER)
                    if (String(name, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                        exif = parseTiff(bytes.read(payload + EXIF_HEADER, payloadLength - EXIF_HEADER))
                    }
                }
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    if (payloadLength >= 5) {
                        val sof = bytes.read(payload, 5)
                        height = u16(sof, 1, false)
                        width = u16(sof, 3, false)
                    }
                    break
                }
                position += 2L + length
            }
        } catch (_: EOFException) {
            // Terpotong: pakai yang sudah terbaca.
        }
        return JpegInfo(width, height, exif?.orientation, exif?.thumbnail)
    }

    private fun parseTiff(tiff: ByteArray): Exif? {
        if (tiff.size < 8) return null
        val little = when {
            u8(tiff, 0) == 'I'.code && u8(tiff, 1) == 'I'.code -> true
            u8(tiff, 0) == 'M'.code && u8(tiff, 1) == 'M'.code -> false
            else -> return null
        }
        if (u16(tiff, 2, little) != 42) return null
        var orientation: Int? = null
        var compression = 6L
        var thumbOffset = -1L
        var thumbLength = -1L
        var ifd = u32(tiff, 4, little)
        // Tepat dua IFD (0 dan 1), jadi rantai yang berputar tidak bisa membuat loop.
        for (index in 0..1) {
            if (ifd < 8 || ifd + 2 > tiff.size) break
            val count = u16(tiff, ifd.toInt(), little)
            if (count > MAX_IFD_ENTRIES || ifd + 2 + count * 12L > tiff.size) break
            for (entry in 0 until count) {
                val at = ifd.toInt() + 2 + entry * 12
                val tag = u16(tiff, at, little)
                val value = when (u16(tiff, at + 2, little)) {
                    3 -> u16(tiff, at + 8, little).toLong()
                    4 -> u32(tiff, at + 8, little)
                    else -> continue
                }
                if (index == 0) {
                    if (tag == 0x0112 && value in 1..8) orientation = value.toInt()
                } else {
                    when (tag) {
                        0x0103 -> compression = value
                        0x0201 -> thumbOffset = value
                        0x0202 -> thumbLength = value
                    }
                }
            }
            val next = ifd + 2 + count * 12L
            ifd = if (next + 4 <= tiff.size) u32(tiff, next.toInt(), little) else 0L
        }
        val valid = compression == 6L && thumbOffset >= 8 && thumbLength >= 4 &&
            thumbOffset <= tiff.size && thumbLength <= tiff.size - thumbOffset
        val thumbnail = if (valid) {
            tiff.copyOfRange(thumbOffset.toInt(), (thumbOffset + thumbLength).toInt())
                .takeIf { u8(it, 0) == 0xFF && u8(it, 1) == 0xD8 }
        } else {
            null
        }
        return Exif(orientation, thumbnail)
    }

    private fun u8(data: ByteArray, at: Int): Int = data[at].toInt() and 0xFF

    private fun u16(data: ByteArray, at: Int, little: Boolean): Int =
        if (little) u8(data, at) or (u8(data, at + 1) shl 8) else (u8(data, at) shl 8) or u8(data, at + 1)

    private fun u32(data: ByteArray, at: Int, little: Boolean): Long {
        val first = u16(data, at, little).toLong()
        val second = u16(data, at + 2, little).toLong()
        return if (little) first or (second shl 16) else (first shl 16) or second
    }
}
