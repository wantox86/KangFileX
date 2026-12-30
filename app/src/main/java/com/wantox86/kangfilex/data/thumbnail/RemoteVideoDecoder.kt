package com.wantox86.kangfilex.data.thumbnail

import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import com.wantox86.kangfilex.domain.thumbnail.AbandonableCalls
import com.wantox86.kangfilex.domain.thumbnail.PreparedDecode
import com.wantox86.kangfilex.domain.thumbnail.RemoteMediaReader
import com.wantox86.kangfilex.domain.thumbnail.RemoteThumbnailSource
import com.wantox86.kangfilex.domain.thumbnail.RemoteVideoLimits
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRequest
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailTransientException
import com.wantox86.kangfilex.domain.thumbnail.TimeoutRetries
import com.wantox86.kangfilex.domain.thumbnail.VideoTimeoutException
import com.wantox86.kangfilex.domain.thumbnail.decodeVideo

/** Satu frame video dari jaringan lewat [MediaDataSource], tanpa mengunduh seluruh berkas. */
class RemoteVideoDecoder(
    private val maxWidthPx: Int,
    private val maxHeightPx: Int,
    private val sourceFor: (String) -> RemoteThumbnailSource?
) {
    private val calls = AbandonableCalls()
    private val retries = TimeoutRetries()

    suspend fun prepare(request: ThumbnailRequest): PreparedDecode<Thumbnail> {
        val source = request.remoteProviderId?.let(sourceFor)
            ?.takeIf { it.thumbnailSourceId == request.key.source }
            ?: throw ThumbnailTransientException("server tidak terhubung")
        if (!retries.allow(request.key)) return PreparedDecode { null }
        val thumbnail = try {
            source.readForThumbnail(request.key.path) { file ->
                val reader = RemoteMediaReader(
                    file, request.key.size, headLimit = RemoteVideoLimits.headLimit(request.key.path)
                )
                calls.decodeVideo(reader) { decode(reader) }
            }
        } catch (e: VideoTimeoutException) {
            if (retries.timedOut(request.key)) throw e
            return PreparedDecode { null }
        }
        retries.succeeded(request.key)
        return PreparedDecode { thumbnail }
    }

    private fun decode(reader: RemoteMediaReader): Thumbnail? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                    reader.readAt(position, buffer, offset, size)

                override fun getSize(): Long = reader.size

                // Handle berkas ditutup oleh readForThumbnail.
                override fun close() = Unit
            })
            fun meta(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
            var width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            var height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (width <= 0 || height <= 0) return null
            val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            if (rotation == 90 || rotation == 270) width = height.also { height = width }
            if (!RemoteVideoLimits.canDecodeFrame(width, height)) return Thumbnail(null, width, height)
            // Kotak persegi: decoder menjaga rasio, apa pun urutan penerapan rotasinya.
            val box = maxOf(maxWidthPx, maxHeightPx)
            // Frame gagal (codec tidak mampu): ikon, resolusi tetap tampil.
            val frame = retriever.getScaledFrameAtTime(
                -1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, box, box
            )
            return Thumbnail(frame, width, height)
        } finally {
            retriever.release()
        }
    }
}
