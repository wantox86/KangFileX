package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ServerConfig
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class SmbEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    /** Reparse point bertag SYMLINK/MOUNT_POINT (junction). Default `false`. */
    val isSymlink: Boolean = false,
    /** FileId server (0 = tidak diketahui); dipakai mendeteksi folder yang sama muncul dua kali dalam satu pohon. */
    val fileId: Long = 0L
)

/**
 * Satu sesi ke satu DiskShare.
 * Path SELALU relatif terhadap root share, memakai '/' sebagai pemisah, tanpa leading slash ("" = root share).
 */
interface SmbShareSession : Closeable {
    val isConnected: Boolean
    fun list(path: String): List<SmbEntry>
    fun openRead(path: String): InputStream
    fun openWrite(path: String, overwrite: Boolean): OutputStream
    fun mkdir(path: String)

    /**
     * Hapus [path]. `recursive = false` = primitif (file, atau folder kosong) dan MENGIKUTI reparse point pada
     * server Windows: jangan dipanggil langsung untuk entri yang mungkin symlink/junction; pakai
     * [SmbDeletePlanner] (dipanggil oleh `SmbVfsProvider.delete`) yang memeriksa entri root dan menolak junction.
     */
    fun delete(path: String, recursive: Boolean)

    /** Hapus FILE biasa (jenis entri sudah diketahui dari listing, jadi cukup 1 round-trip). Default: [delete]. */
    fun deleteFile(path: String) = delete(path, recursive = false)

    /** Hapus folder KOSONG (jenis sudah diketahui dari listing). Default: [delete]. */
    fun deleteDir(path: String) = delete(path, recursive = false)

    /** Hapus link bertipe FILE itu sendiri (tanpa mengikuti target). Default: tidak didukung. */
    fun deleteLink(path: String) {
        throw java.io.IOException("Hapus symlink tidak didukung oleh sesi SMB ini")
    }
    fun rename(oldPath: String, newPath: String)
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean
}

fun interface SmbSessionConnector {
    fun connect(config: ServerConfig, secret: String?): SmbShareSession
}
