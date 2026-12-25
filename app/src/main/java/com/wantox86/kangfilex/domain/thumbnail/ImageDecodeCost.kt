package com.wantox86.kangfilex.domain.thumbnail

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Batas decode gambar. Alokasi decoder terjadi di memori NATIVE: gambar raksasa tidak melempar OOM yang bisa
 * ditangkap, proses langsung dibunuh lowmemorykiller. Karena itu keputusan diambil dari header, sebelum decode.
 *
 * Dua kelas berkas:
 * - streaming (PNG biasa, JPEG baseline, WebP lossy sederhana): decoder memperkecil sambil membaca, memori kecil;
 * - buffer penuh (PNG interlaced, JPEG progressive/multi-scan, HEIC, GIF, WebP lain, format tak dikenal):
 *   seluruh gambar sempat ada di memori, jadi dibatasi berdasarkan perkiraan byte.
 */
object ImageDecodeLimits {
    private const val MIB = 1024L * 1024

    /** Batas piksel jalur streaming: masih memuat kamera 200MP dan JPEG 400MP; di atas itu hanya membakar CPU. */
    const val MAX_STREAMING_PIXELS = 500_000_000L

    /** Cukup untuk HEIC 108MP (12032x9024x4 = 434 MB). */
    private const val MAX_BUFFER_BYTES = 480 * MIB
    private const val MAX_BUFFER_BYTES_LOW_RAM = 96 * MIB

    /** Di atas ini decode dianggap berat dan dijalankan satu per satu. */
    private const val HEAVY_BUFFER_BYTES = 64 * MIB
    private const val HEAVY_STREAMING_PIXELS = 50_000_000L

    fun bufferBudget(totalMemBytes: Long, lowRamDevice: Boolean): Long =
        minOf(if (lowRamDevice) MAX_BUFFER_BYTES_LOW_RAM else MAX_BUFFER_BYTES, totalMemBytes / 4)

    /** [bufferBytesPerPixel] = 0 untuk jalur streaming. */
    fun decide(width: Int, height: Int, bufferBytesPerPixel: Double, budgetBytes: Long): DecodeDecision {
        val pixels = width.toLong() * height.toLong()
        if (width <= 0 || height <= 0) return DecodeDecision.ICON_ONLY
        if (bufferBytesPerPixel <= 0.0) {
            return when {
                pixels > MAX_STREAMING_PIXELS -> DecodeDecision.ICON_ONLY
                pixels > HEAVY_STREAMING_PIXELS -> DecodeDecision.HEAVY
                else -> DecodeDecision.NORMAL
            }
        }
        val bytes = pixels * bufferBytesPerPixel
        return when {
            bytes > budgetBytes -> DecodeDecision.ICON_ONLY
            bytes > HEAVY_BUFFER_BYTES -> DecodeDecision.HEAVY
            else -> DecodeDecision.NORMAL
        }
    }
}

enum class DecodeDecision { NORMAL, HEAVY, ICON_ONLY }

/** Membaca header (berdasarkan isi, bukan ekstensi) untuk memperkirakan memori decode. */
object ImageHeaderSniffer {
    private const val STREAMING = 0.0
    private const val RGBA = 4.0
    private const val RGBA_16 = 8.0

    /** Terburuk untuk JPEG yang header-nya tidak terbaca: koefisien 4 komponen penuh. */
    private const val JPEG_WORST = 8.0

    /** @return perkiraan byte per piksel yang harus dibuffer penuh; 0 = decoder bisa streaming. */
    fun bufferBytesPerPixel(input: InputStream): Double {
        val data = DataInputStream(input)
        val head = ByteArray(16)
        return try {
            data.readFully(head, 0, 2)
            if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return jpeg(data)
            data.readFully(head, 2, 14)
            when {
                head.matches(0, "\u0089PNG") -> png(data)
                head.matches(0, "RIFF") && head.matches(8, "WEBP") ->
                    if (head.matches(12, "VP8 ")) STREAMING else RGBA
                else -> RGBA // HEIC, GIF, dan yang tidak dikenal
            }
        } catch (_: EOFException) {
            RGBA
        }
    }

    private fun ByteArray.matches(offset: Int, text: String): Boolean =
        text.indices.all { this[offset + it] == text[it].code.toByte() }

    /** Setelah 16 byte pertama: width(4, offset 16), height(4), depth, color, compression, filter, interlace. */
    private fun png(data: DataInputStream): Double {
        data.readInt()
        data.readInt()
        val depth = data.readUnsignedByte()
        repeat(3) { data.readUnsignedByte() }
        val interlaced = data.readUnsignedByte() != 0
        return when {
            !interlaced -> STREAMING
            depth == 16 -> RGBA_16
            else -> RGBA
        }
    }

    private fun jpeg(data: DataInputStream): Double {
        var components = 0
        var coefficientBytes = JPEG_WORST
        try {
            repeat(MAX_JPEG_SEGMENTS) {
                if (data.readUnsignedByte() != 0xFF) return JPEG_WORST
                var marker = data.readUnsignedByte()
                while (marker == 0xFF) marker = data.readUnsignedByte()
                // FF 00 bukan marker: libjpeg membuangnya sebagai sampah, jadi "length" sesudahnya tak bisa dipercaya.
                if (marker == 0x00) return JPEG_WORST
                if (marker == 0x01 || marker in 0xD0..0xD8) return@repeat
                val length = data.readUnsignedShort() - 2
                if (length < 0) return JPEG_WORST
                val segment = ByteArray(length)
                data.readFully(segment)
                when (marker) {
                    // SOFn (kecuali DHT C4, JPG C8, DAC CC)
                    in 0xC0..0xCF -> if (marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                        components = segment[5].toInt() and 0xFF
                        coefficientBytes = coefficientBytesPerPixel(segment, components)
                        // Progressive/lossless/aritmetika: seluruh koefisien dibuffer.
                        if (marker != 0xC0 && marker != 0xC1) return coefficientBytes
                    }
                    // Sekuensial: scan pertama yang tidak memuat semua komponen = multi-scan.
                    0xDA -> return if (components > 0 && (segment[0].toInt() and 0xFF) >= components) {
                        STREAMING
                    } else {
                        coefficientBytes
                    }
                }
            }
        } catch (_: EOFException) {
            return coefficientBytes
        } catch (_: IndexOutOfBoundsException) {
            return JPEG_WORST
        }
        return coefficientBytes
    }

    /** 2 byte per koefisien, mengikuti subsampling: 4:2:0 = 3, 4:4:4 = 6. */
    private fun coefficientBytesPerPixel(sof: ByteArray, components: Int): Double {
        val factors = (0 until components).map { sof[7 + it * 3].toInt() and 0xFF }
        val maxH = factors.maxOfOrNull { it shr 4 } ?: 0
        val maxV = factors.maxOfOrNull { it and 0x0F } ?: 0
        if (maxH == 0 || maxV == 0) return JPEG_WORST
        return 2.0 * factors.sumOf { (it shr 4) * (it and 0x0F) } / (maxH * maxV)
    }

    private const val MAX_JPEG_SEGMENTS = 1000
}
