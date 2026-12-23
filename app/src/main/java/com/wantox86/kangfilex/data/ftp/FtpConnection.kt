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
     * Memverifikasi dan mengembalikan ukuran file di server dalam byte (mode BINARY)
     * secara konservatif melalui jalur SIZE -> MLST -> listing folder induk.
     *
     * Kontrak hasil:
     * - Mengembalikan ukuran file (>= 0) bila ukuran dapat diketahui secara andal dari server
     *   (untuk hasil listing berukuran 0 byte, hanya dikembalikan `0L` bila ada file lain berukuran > 0
     *   sebagai bukti server melaporkan ukuran).
     * - Mengembalikan `null` bila ukuran/keberadaan file tidak bisa dibuktikan secara meyakinkan
     *   (mis. MLST 550 yang ambigu, listing gagal/kosong, dotfile yang tidak muncul di listing,
     *   nama file non-ASCII yang tidak cocok di listing karena potensi perbedaan charset/encoding
     *   seperti UTF-8 vs Latin-1 atau listing terbatas, atau ukuran 0 tanpa bukti pelaporan ukuran)
     *   sehingga verifikasi dilewati.
     * - Melempar [java.io.FileNotFoundException] hanya bila listing induk berhasil, non-kosong,
     *   nama file ASCII dan bukan dotfile, serta tidak ada entri yang cocok (persis, case-insensitive,
     *   maupun normalisasi Unicode NFC/NFD).
     */
    fun size(path: String): Long? = null

    /**
     * Dipanggil tepat sebelum stream data upload ditutup; untuk TLS menguras input soket data
     * supaya penutupan tidak memicu RST.
     */
    fun prepareDataClose() {}

    /** Batas diam (ms) kanal data sebelum transfer dianggap stall. */
    val dataTimeoutMs: Long get() = FtpTimeouts.DEFAULT_DATA_TIMEOUT_MS

    /**
     * Memutus koneksi secara paksa TANPA menunggu server (tanpa QUIT/balasan), aman dipanggil dari
     * thread lain saat read/write data sedang blocking. Koneksi tidak bisa dipakai lagi sesudahnya.
     * Default: [close] (cukup untuk implementasi yang tidak blocking).
     */
    fun abort() { close() }

    override fun close()
}

fun interface FtpConnector {
    fun open(config: ServerConfig, secret: String?): FtpConnection

    /**
     * Seperti [open] tetapi connect/login yang sedang blocking bisa diputus lewat [signal]. Default
     * mengabaikan [signal] (untuk implementasi yang tidak blocking).
     */
    fun open(config: ServerConfig, secret: String?, signal: FtpAbortSignal): FtpConnection = open(config, secret)
}

/** Sinyal sekali pakai untuk memutus satu percobaan connect dari thread lain. */
class FtpAbortSignal {
    private var action: (() -> Unit)? = null

    @get:Synchronized
    var isAborted = false
        private set

    /** Daftarkan aksi pemutus; langsung dijalankan bila [abort] sudah dipanggil sebelumnya. */
    @Synchronized
    fun onAbort(block: () -> Unit) {
        if (isAborted) block() else action = block
    }

    @Synchronized
    fun abort() {
        isAborted = true
        action?.let { runCatching(it) }
        action = null
    }
}

object FtpTimeouts {
    /** Default batas diam kanal data (dan balasan kontrol): 45 detik. */
    const val DEFAULT_DATA_TIMEOUT_MS = 45_000L
    const val MIN_DATA_TIMEOUT_MS = 1_000L
}
