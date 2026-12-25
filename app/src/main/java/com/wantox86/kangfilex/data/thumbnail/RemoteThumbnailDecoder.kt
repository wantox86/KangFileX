package com.wantox86.kangfilex.data.thumbnail

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import com.wantox86.kangfilex.domain.thumbnail.DecodeDecision
import com.wantox86.kangfilex.domain.thumbnail.ImageDecodeLimits
import com.wantox86.kangfilex.domain.thumbnail.ImageHeaderSniffer
import com.wantox86.kangfilex.domain.thumbnail.JpegExifParser
import com.wantox86.kangfilex.domain.thumbnail.JpegInfo
import com.wantox86.kangfilex.domain.thumbnail.PreparedDecode
import com.wantox86.kangfilex.domain.thumbnail.RemoteBytes
import com.wantox86.kangfilex.domain.thumbnail.RemoteImageRules
import com.wantox86.kangfilex.domain.thumbnail.RemoteThumbnailSource
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRequest
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRules
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailTransientException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

/** Gambar dari jaringan: thumbnail EXIF dulu; unduh penuh hanya untuk berkas kecil. */
class RemoteThumbnailDecoder(
    private val maxWidthPx: Int,
    private val maxHeightPx: Int,
    private val bufferBudgetBytes: Long,
    private val sourceFor: (String) -> RemoteThumbnailSource?
) {
    private class Fetched(val info: JpegInfo?, val embedded: Bitmap?, val full: ByteArray?)

    suspend fun prepare(request: ThumbnailRequest): PreparedDecode<Thumbnail> {
        val source = request.remoteProviderId?.let(sourceFor)
            ?.takeIf { it.thumbnailSourceId == request.key.source }
            ?: throw ThumbnailTransientException("server tidak terhubung")
        val context = currentCoroutineContext()
        val size = request.key.size
        // Handle ditutup sebelum decode penuh: koneksi tidak ditahan selama decode.
        val fetched = source.readForThumbnail(request.key.path) { file ->
            val bytes = RemoteBytes(file, size, { context.ensureActive() })
            val info = JpegExifParser.parse(bytes)
            val embedded = info?.let(::decodeEmbedded)
            val full = if (embedded == null && RemoteImageRules.canDownloadFully(size)) {
                bytes.read(0, size.toInt())
            } else {
                null
            }
            Fetched(info, embedded, full)
        }
        val info = fetched.info
        return when {
            fetched.embedded != null -> PreparedDecode {
                Thumbnail(fetched.embedded, checkNotNull(info).displayWidth, info.displayHeight)
            }
            fetched.full != null -> prepareFull(fetched.full)
            // Terlalu besar: ikon, resolusi tetap ditampilkan bila header terbaca.
            else -> PreparedDecode { info?.let { Thumbnail(null, it.displayWidth, it.displayHeight) } }
        }
    }

    private fun prepareFull(data: ByteArray): PreparedDecode<Thumbnail> {
        val bytesPerPixel = ImageHeaderSniffer.bufferBytesPerPixel(ByteArrayInputStream(data))
        val (width, height) = readSize(data)
        return when (ImageDecodeLimits.decide(width, height, bytesPerPixel, bufferBudgetBytes)) {
            DecodeDecision.ICON_ONLY -> PreparedDecode { Thumbnail(null, width, height) }
            DecodeDecision.HEAVY -> PreparedDecode(heavy = true) { Thumbnail(decode(data), width, height) }
            DecodeDecision.NORMAL -> PreparedDecode { Thumbnail(decode(data), width, height) }
        }
    }

    /** `null` = tidak ada atau tidak bisa dipakai (jatuh ke jalur unduh penuh). */
    private fun decodeEmbedded(info: JpegInfo): Bitmap? {
        val data = info.thumbnail ?: return null
        if (info.width <= 0 || info.height <= 0) return null
        return try {
            val (width, height) = readSize(data)
            if (width.toLong() * height > MAX_EMBEDDED_PIXELS) return null
            val bytesPerPixel = ImageHeaderSniffer.bufferBytesPerPixel(ByteArrayInputStream(data))
            if (ImageDecodeLimits.decide(width, height, bytesPerPixel, bufferBudgetBytes) != DecodeDecision.NORMAL) {
                return null
            }
            // Thumbnail yang membawa EXIF sendiri sudah diputar ImageDecoder; jangan diputar dua kali.
            val own = JpegExifParser.parse(memoryBytes(data))?.orientation
            orient(decode(data), if (own == null) info.orientation ?: 1 else 1)
        } catch (_: Exception) {
            null
        }
    }

    private fun memoryBytes(data: ByteArray) = RemoteBytes(
        object : com.wantox86.kangfilex.domain.thumbnail.RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                System.arraycopy(data, fileOffset.toInt(), buffer, offset, length)
                return length
            }

            override fun close() = Unit
        },
        data.size.toLong(),
        {}
    )

    private fun orient(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> matrix.apply { setRotate(90f); postScale(-1f, 1f) }
            6 -> matrix.setRotate(90f)
            7 -> matrix.apply { setRotate(270f); postScale(-1f, 1f) }
            8 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private class HeaderOnly(val width: Int, val height: Int) : RuntimeException()

    private fun source(data: ByteArray) = ImageDecoder.createSource(ByteBuffer.wrap(data))

    private fun readSize(data: ByteArray): Pair<Int, Int> =
        try {
            ImageDecoder.decodeBitmap(source(data)) { _, info, _ ->
                throw HeaderOnly(info.size.width, info.size.height)
            }
            error("header listener tidak dipanggil")
        } catch (header: HeaderOnly) {
            header.width to header.height
        }

    private fun decode(data: ByteArray): Bitmap =
        ImageDecoder.decodeBitmap(source(data)) { decoder, info, _ ->
            val (w, h) = ThumbnailRules.fitWithin(info.size.width, info.size.height, maxWidthPx, maxHeightPx)
            decoder.setTargetSize(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    private companion object {
        const val MAX_EMBEDDED_PIXELS = 4_000_000L
    }
}
