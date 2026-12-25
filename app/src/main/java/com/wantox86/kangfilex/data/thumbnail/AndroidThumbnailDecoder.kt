package com.wantox86.kangfilex.data.thumbnail

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import com.wantox86.kangfilex.domain.thumbnail.DecodeDecision
import com.wantox86.kangfilex.domain.thumbnail.ImageDecodeLimits
import com.wantox86.kangfilex.domain.thumbnail.ImageHeaderSniffer
import com.wantox86.kangfilex.domain.thumbnail.MediaKind
import com.wantox86.kangfilex.domain.thumbnail.PreparedDecode
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRequest
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRules
import java.io.File

/**
 * [width]/[height] = resolusi ASLI berkas sesuai orientasi tampil (bukan ukuran [bitmap]).
 * [bitmap] `null` = terlalu besar untuk di-decode: tampilkan ikon, resolusi tetap ada.
 */
class Thumbnail(val bitmap: Bitmap?, val width: Int, val height: Int)

/** Decode dengan API platform saja. Blocking: panggil di luar main thread. */
class AndroidThumbnailDecoder(
    private val maxWidthPx: Int,
    private val maxHeightPx: Int,
    private val bufferBudgetBytes: Long
) {

    fun prepare(request: ThumbnailRequest): PreparedDecode<Thumbnail> {
        val file = File(request.key.path)
        // isFile menolak FIFO/device yang bisa membuat decoder menggantung.
        if (!file.isFile) return PreparedDecode { null }
        return when (request.kind) {
            MediaKind.IMAGE -> prepareImage(file)
            MediaKind.VIDEO -> PreparedDecode { decodeVideo(file) }
        }
    }

    private fun prepareImage(file: File): PreparedDecode<Thumbnail> {
        val bytesPerPixel = file.inputStream().buffered().use(ImageHeaderSniffer::bufferBytesPerPixel)
        val (width, height) = readSize(file)
        return when (ImageDecodeLimits.decide(width, height, bytesPerPixel, bufferBudgetBytes)) {
            DecodeDecision.ICON_ONLY -> PreparedDecode { Thumbnail(null, width, height) }
            DecodeDecision.HEAVY -> PreparedDecode(heavy = true) { decodeImage(file, width, height) }
            DecodeDecision.NORMAL -> PreparedDecode { decodeImage(file, width, height) }
        }
    }

    private class HeaderOnly(val width: Int, val height: Int) : RuntimeException()

    /** Hanya header: listener dipanggil sebelum alokasi piksel, lalu decode dibatalkan dengan exception. */
    private fun readSize(file: File): Pair<Int, Int> =
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { _, info, _ ->
                throw HeaderOnly(info.size.width, info.size.height)
            }
            error("header listener tidak dipanggil")
        } catch (header: HeaderOnly) {
            header.width to header.height
        }

    /** ImageDecoder sudah menerapkan orientasi EXIF, termasuk pada ukuran yang dilaporkan header. */
    private fun decodeImage(file: File, width: Int, height: Int): Thumbnail {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            // Berkas bisa diganti sejak header diperiksa; batas tidak boleh terlewati.
            check(info.size.width == width && info.size.height == height) { "berkas berubah" }
            val (w, h) = ThumbnailRules.fitWithin(width, height, maxWidthPx, maxHeightPx)
            decoder.setTargetSize(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return Thumbnail(bitmap, width, height)
    }

    private fun decodeVideo(file: File): Thumbnail? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            fun meta(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
            var width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            var height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            if (rotation == 90 || rotation == 270) width = height.also { height = width }
            // Kotak persegi: decoder menjaga rasio, apa pun urutan penerapan rotasinya.
            val box = maxOf(maxWidthPx, maxHeightPx)
            val frame = retriever.getScaledFrameAtTime(
                -1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, box, box
            ) ?: return null
            return Thumbnail(frame, width, height)
        } finally {
            retriever.release()
        }
    }
}
