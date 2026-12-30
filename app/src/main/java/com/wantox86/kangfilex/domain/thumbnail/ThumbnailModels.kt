package com.wantox86.kangfilex.domain.thumbnail

import com.wantox86.kangfilex.domain.model.VfsFile

enum class MediaKind { IMAGE, VIDEO }

/** Kunci cache: berkas yang ditimpa (ukuran/mtime berubah) otomatis dianggap berkas baru. */
data class ThumbnailKey(
    val path: String,
    val size: Long,
    val lastModified: Long,
    /** Server + share untuk berkas jaringan; kosong = lokal. */
    val source: String = ""
)

data class ThumbnailRequest(
    val key: ThumbnailKey,
    val kind: MediaKind,
    /** `null` = berkas lokal. */
    val remoteProviderId: String? = null
)

object ThumbnailRules {
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "3gp", "mov")

    fun mediaKind(name: String): MediaKind? =
        when (name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)) {
            in IMAGE_EXTENSIONS -> MediaKind.IMAGE
            in VIDEO_EXTENSIONS -> MediaKind.VIDEO
            else -> null
        }

    /**
     * `null` = tampilkan ikon biasa. Hanya berkas LOKAL; berkas jaringan lewat [remoteRequestFor].
     */
    fun requestFor(file: VfsFile, localProviderId: String): ThumbnailRequest? {
        if (file.providerId != localProviderId || file.isDirectory || file.size < 0L) return null
        val kind = mediaKind(file.name) ?: return null
        return ThumbnailRequest(ThumbnailKey(file.path, file.size, file.lastModified), kind)
    }

    /** Jaringan: gambar dan video, bukan symlink; gambar non-JPEG besar tidak dibuka sama sekali. */
    fun remoteRequestFor(file: VfsFile, sourceId: String): ThumbnailRequest? {
        if (file.isDirectory || file.isSymlink || file.size <= 0L) return null
        val kind = mediaKind(file.name) ?: return null
        if (kind == MediaKind.IMAGE && !RemoteImageRules.isJpegName(file.name) &&
            !RemoteImageRules.canDownloadFully(file.size)
        ) {
            return null
        }
        return ThumbnailRequest(
            ThumbnailKey(file.path, file.size, file.lastModified, sourceId),
            kind,
            file.providerId
        )
    }

    fun formatResolution(width: Int, height: Int): String =
        if (width > 0 && height > 0) "${width}x$height" else ""

    /** Perkecil (tanpa pernah memperbesar) agar muat di kotak [maxWidth] x [maxHeight], rasio tetap. */
    fun fitWithin(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return maxWidth to maxHeight
        val scale = minOf(1.0, maxWidth.toDouble() / width, maxHeight.toDouble() / height)
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }
}
