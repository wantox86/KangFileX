package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.model.ServerConfig
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class SftpEntry(
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    val lastModified: Long
)

/**
 * Satu kanal SFTP di atas sebuah sesi SSH. Tidak thread-safe, TIDAK boleh dipakai bersamaan dengan
 * stream terbuka dari kanal yang sama (protokol SFTP JSch tidak mendukung itu) — karena itu tiap stream
 * baca/tulis memakai kanal tersendiri. Semua method blocking & boleh melempar IOException.
 */
interface SftpChannel : Closeable {
    fun isAlive(): Boolean
    fun list(path: String): List<SftpEntry>

    /** `null` bila path tidak ada. Mengikuti symlink; symlink rusak dilaporkan apa adanya. */
    fun stat(path: String): SftpEntry?
    fun mkdir(path: String)
    fun deleteFile(path: String)
    fun removeDir(path: String)
    fun rename(oldPath: String, newPath: String)
    fun openRead(path: String): InputStream

    /** Bila [overwrite] false dan path sudah ada: lempar [java.nio.file.FileAlreadyExistsException] sebelum membuka. */
    fun openWrite(path: String, overwrite: Boolean): OutputStream

    /** Ukuran file saat ini; lempar [java.io.FileNotFoundException] bila tidak ada. */
    fun size(path: String): Long

    /** Direktori home pengguna di server (realpath "."), atau `null` bila tidak diketahui. */
    fun home(): String?

    /**
     * Path kanonis (symlink diselesaikan di server, SSH_FXP_REALPATH) atau `null` bila server tak mendukung/gagal.
     * Default `null` = tak diketahui.
     */
    fun realpath(path: String): String? = null

    override fun close()
}

/** Sesi SSH terotentikasi (host key sudah diverifikasi TOFU). */
interface SftpSessionHandle : Closeable {
    fun isAlive(): Boolean
    fun openChannel(): SftpChannel
    override fun close()
}

fun interface SftpConnector {
    /** Membuka sesi: connect, verifikasi host key (TOFU), autentikasi. Lempar VfsConnectionException bila gagal. */
    fun open(config: ServerConfig, secret: String?): SftpSessionHandle
}
