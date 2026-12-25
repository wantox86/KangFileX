package com.wantox86.kangfilex.data.thumbnail

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import com.wantox86.kangfilex.domain.thumbnail.MediaKind
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRequest
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRules
import java.io.File

/** [width]/[height] = resolusi ASLI berkas sesuai orientasi tampil (bukan ukuran [bitmap]). */
class Thumbnail(val bitmap: Bitmap, val width: Int, val height: Int)

/** Decode dengan API platform saja. Blocking: panggil di luar main thread. */
class AndroidThumbnailDecoder(private val maxWidthPx: Int, private val maxHeightPx: Int) {

    fun decode(request: ThumbnailRequest): Thumbnail? {
        val file = File(request.key.path)
        // isFile menolak FIFO/device yang bisa membuat decoder menggantung.
        if (!file.isFile) return null
        return when (request.kind) {
            MediaKind.IMAGE -> decodeImage(file)
            MediaKind.VIDEO -> decodeVideo(file)
        }
    }

    /** ImageDecoder sudah menerapkan orientasi EXIF, termasuk pada ukuran yang dilaporkan header. */
    private fun decodeImage(file: File): Thumbnail {
        var width = 0
        var height = 0
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            width = info.size.width
            height = info.size.height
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
