package com.wantox86.kangfilex.domain.thumbnail

import java.io.Closeable
import java.io.EOFException

/** Berkas jarak jauh yang bisa dibaca per potongan. Semua panggilan blocking. */
interface RemoteFile : Closeable {
    /** @return jumlah byte terbaca (boleh kurang dari [length]), atau -1 bila sudah di akhir berkas. */
    fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

/** Sumber berkas untuk thumbnail, terpisah dari jalur transfer/listing. */
interface RemoteThumbnailSource {
    /** Identitas server + share; bagian dari kunci cache. */
    val thumbnailSourceId: String

    /** Handle selalu ditutup setelah [block], termasuk saat gagal atau dibatalkan. */
    suspend fun <T> readForThumbnail(path: String, block: suspend (RemoteFile) -> T): T
}

/** Gagal karena kondisi koneksi, bukan sifat berkas: jangan di-cache sebagai gagal. */
open class ThumbnailTransientException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/**
 * Pembaca hemat: hanya blok yang diminta yang diunduh, lalu disimpan sehingga tidak pernah diunduh dua kali.
 * [ensureActive] dipanggil sebelum TIAP permintaan jaringan agar pembatalan benar-benar menghentikan pembacaan.
 */
class RemoteBytes(
    private val file: RemoteFile,
    val size: Long,
    private val ensureActive: () -> Unit,
    private val blockSize: Int = 32 * 1024
) {
    private val blocks = HashMap<Long, ByteArray>()

    /** Persis [length] byte mulai [offset]; di luar ukuran berkas = [EOFException]. */
    fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > size - length) throw EOFException("di luar berkas")
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val position = offset + done
            val block = block(position / blockSize)
            val from = (position % blockSize).toInt()
            val count = minOf(block.size - from, length - done)
            System.arraycopy(block, from, out, done, count)
            done += count
        }
        return out
    }

    private fun block(index: Long): ByteArray = blocks.getOrPut(index) {
        val start = index * blockSize
        val data = ByteArray(minOf(blockSize.toLong(), size - start).toInt())
        var filled = 0
        while (filled < data.size) {
            ensureActive()
            val count = file.read(start + filled, data, filled, data.size - filled)
            if (count <= 0) throw EOFException("berkas lebih pendek dari listing")
            filled += count
        }
        data
    }
}

object RemoteImageRules {
    /** Batas unduh penuh bila tidak ada thumbnail bawaan. */
    const val MAX_FULL_DOWNLOAD_BYTES = 3L * 1024 * 1024

    private val JPEG_EXTENSIONS = setOf("jpg", "jpeg")

    fun canDownloadFully(size: Long): Boolean = size in 1..MAX_FULL_DOWNLOAD_BYTES

    fun isJpegName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in JPEG_EXTENSIONS
}
