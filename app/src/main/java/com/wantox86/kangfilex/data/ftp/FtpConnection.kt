package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ServerConfig
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class FtpEntry(
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    val lastModified: Long
)

/**
 * Satu koneksi kontrol FTP (sudah login, mode biner, UTF-8).
 * Tidak thread-safe; pemilik harus menserialkan perintah.
 * Semua method blocking & boleh melempar IOException.
 */
interface FtpConnection : Closeable {
    fun isAlive(): Boolean
    fun list(path: String): List<FtpEntry>
    fun exists(path: String): Boolean
    fun mkdir(path: String)
    fun deleteFile(path: String)
    fun removeDir(path: String)
    fun rename(oldPath: String, newPath: String)

    /** Mulai RETR; stream data dikembalikan, WAJIB diikuti completePendingCommand() setelah stream ditutup. */
    fun retrieveStream(path: String): InputStream

    /** Mulai STOR (overwrite=true) atau semantik eksklusif: bila overwrite=false & file sudah ada lempar java.nio.file.FileAlreadyExistsException sebelum membuka. */
    fun storeStream(path: String, overwrite: Boolean): OutputStream

    /** Mengembalikan true bila transfer terakhir sukses (balasan 226/250). */
    fun completePendingCommand(): Boolean

    /**
     * Memverifikasi dan mengembalikan ukuran file di server dalam byte (mode BINARY).
     *
     * Kontrak hasil:
     * - Mengembalikan ukuran file (>= 0) bila ukuran dapat diketahui dari server.
     * - Mengembalikan `null` bila ukuran/keberadaan file tidak bisa dibuktikan sehingga verifikasi dilewati.
     * - Melempar [java.io.FileNotFoundException] bila server terbukti tidak memiliki file tersebut.
     */
    fun size(path: String): Long? = null

    /**
     * Dipanggil tepat sebelum stream data upload ditutup; untuk TLS menguras input soket data
     * supaya penutupan tidak memicu RST.
     */
    fun prepareDataClose() {}

    override fun close()
}

fun interface FtpConnector {
    fun open(config: ServerConfig, secret: String?): FtpConnection
}
