package com.wantox86.kangfilex.data.ftp

import android.util.Log
import com.wantox86.kangfilex.domain.vfs.AbortableStream
import com.wantox86.kangfilex.domain.vfs.TransferStalledException
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class FtpInputStream(
    delegate: InputStream,
    private val connection: FtpConnection,
    private val ownsConnection: Boolean
) : FilterInputStream(delegate), AbortableStream {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var reachedEof = false

    @Volatile
    private var aborted = false

    /** Putus paksa dari thread lain (Cancel): read yang sedang blocking lepas dengan exception. */
    override fun abort() {
        aborted = true
        connection.abort()
    }

    private inline fun <T> guarded(block: () -> T): T {
        try {
            return block()
        } catch (e: SocketTimeoutException) {
            // Server diam melewati batas: koneksi dianggap mati, jangan tunggu balasan kontrol lagi.
            aborted = true
            runCatching { connection.abort() }
            throw TransferStalledException(connection.dataTimeoutMs, e)
        }
    }

    override fun read(): Int {
        val result = guarded { `in`.read() }
        if (result == -1) reachedEof = true
        return result
    }

    override fun read(b: ByteArray): Int {
        val result = guarded { `in`.read(b) }
        if (result == -1) reachedEof = true
        return result
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val result = guarded { `in`.read(b, off, len) }
        if (result == -1) reachedEof = true
        return result
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var firstError: Throwable? = null
        try {
            try {
                super.close()
            } catch (t: Throwable) {
                if (!aborted) firstError = t
            }
            val completedOk = if (aborted) true else try {
                connection.completePendingCommand()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
                true
            }
            if (!completedOk && reachedEof) {
                val err = IOException("Download FTP gagal diselesaikan server")
                if (firstError == null) firstError = err else firstError.addSuppressed(err)
            }
        } finally {
            if (ownsConnection) {
                try {
                    connection.close()
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t else firstError.addSuppressed(t)
                }
            }
        }
        if (firstError != null) {
            if (firstError is IOException) throw firstError
            throw IOException("Gagal menutup stream baca FTP", firstError)
        }
    }
}

/**
 * Stream tulis FTP yang menyelesaikan perintah transfer tertunda ([FtpConnection.completePendingCommand])
 * dan menutup koneksi terdedikasi saat [close] dipanggil.
 *
 * Setelah transfer selesai dan [path] tersedia, [close] menjalankan verifikasi upload bertingkat
 * melalui [FtpConnection.size] (SIZE -> MLST -> listing folder induk):
 * - Bila ukuran remote diketahui dan berbeda dari jumlah byte yang ditulis (mismatch terbukti),
 *   [close] mencoba menghapus file secara best-effort (`DELE` via [FtpConnection.deleteFile]) lalu
 *   melempar [IOException] biasa; pemanggil (`TransferEngine.processFile`) juga tetap menjalankan
 *   cleanup file parsial.
 * - Bila file tidak ditemukan di server ([FileNotFoundException]), [close] melempar
 *   [UploadUnverifiedException] tanpa menghapus file di server (`DELE` tidak dipanggil oleh stream
 *   maupun `TransferEngine.processFile`), guna menghindari penghapusan destruktif pada false-negative.
 * - Bila verifikasi tidak bisa dibuktikan ([FtpConnection.size] mengembalikan `null` atau gagal
 *   karena galat non-[FileNotFoundException]), verifikasi dilewati.
 *
 * Catatan batasan yang diterima:
 * - Mismatch ukuran dihitung dari ukuran remote yang bisa basi (mis. cache listing atau frontend
 *   asinkron pada server), sehingga `DELE` dapat salah sasaran pada kasus langka.
 * - Verifikasi lewat listing penuh folder induk (ketika SIZE dan MLST tidak berguna) menambah
 *   biaya jaringan dan parsing per upload.
 *
 * Catatan: pemanggilan [close] pada upload yang dibatalkan atau gagal di tengah jalan dapat menutup
 * transfer parsial seolah selesai normal sehingga server memotong file pada ukuran parsial.
 * Pembersihan file parsial bergantung pada pemanggil (`TransferEngine.processFile` memanggil
 * `destProvider.delete` di dalam blok `NonCancellable`).
 */
class FtpOutputStream(
    delegate: OutputStream,
    private val connection: FtpConnection,
    private val ownsConnection: Boolean,
    private val path: String? = null
) : FilterOutputStream(delegate), AbortableStream {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var bytesWritten: Long = 0L

    @Volatile
    private var aborted = false

    @Volatile
    private var stalled = false

    /** Nanotime awal write yang sedang berjalan; 0 = tidak ada write blocking. */
    @Volatile
    private var writeStartNanos = 0L

    private var watchdog: ScheduledFuture<*>? = null

    init {
        // Soket data tidak punya timeout tulis; pantau write yang menggantung dan putus paksa.
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(connection.dataTimeoutMs)
        val checkMs = (connection.dataTimeoutMs / 4).coerceIn(50L, 5_000L)
        watchdog = WATCHDOG.scheduleWithFixedDelay({
            val start = writeStartNanos
            if (start != 0L && System.nanoTime() - start > timeoutNanos && !aborted) {
                stalled = true
                aborted = true
                // abort bisa blocking (tutup soket TLS); jangan menahan watchdog stream lain.
                Thread({ runCatching { connection.abort() } }, "ftp-write-abort")
                    .apply { isDaemon = true }
                    .start()
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS)
    }

    /** Putus paksa dari thread lain (Cancel): write yang sedang blocking lepas dengan exception. */
    override fun abort() {
        aborted = true
        watchdog?.cancel(false)
        connection.abort()
    }

    private inline fun guardedWrite(block: () -> Unit) {
        writeStartNanos = System.nanoTime()
        try {
            block()
        } catch (e: SocketTimeoutException) {
            stalled = true
            aborted = true
            runCatching { connection.abort() }
            throw TransferStalledException(connection.dataTimeoutMs, e)
        } catch (e: IOException) {
            if (stalled) throw TransferStalledException(connection.dataTimeoutMs, e)
            throw e
        } finally {
            writeStartNanos = 0L
        }
    }

    override fun write(b: Int) {
        guardedWrite { out.write(b) }
        bytesWritten++
    }

    override fun write(b: ByteArray) {
        guardedWrite { out.write(b) }
        bytesWritten += b.size
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        guardedWrite { out.write(b, off, len) }
        bytesWritten += len
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        watchdog?.cancel(false)
        if (aborted) {
            closeAborted()
            return
        }
        var firstError: Throwable? = null
        try {
            try {
                out.flush()
            } catch (t: Throwable) {
                firstError = t
            }
            runCatching { connection.prepareDataClose() }
            try {
                out.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            val completedOk = try {
                connection.completePendingCommand()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
                true
            }
            if (!completedOk) {
                val err = IOException("Upload FTP gagal diselesaikan server")
                if (firstError == null) firstError = err else firstError.addSuppressed(err)
            }
            val verifyPath = path
            if (firstError == null && verifyPath != null) {
                var missing = false
                val remote = try {
                    connection.size(verifyPath)
                } catch (_: FileNotFoundException) {
                    missing = true
                    null
                } catch (t: Throwable) {
                    runCatching {
                        Log.w(TAG, "Gagal memverifikasi ukuran file setelah upload: ${t.javaClass.simpleName}")
                    }
                    null
                }
                when {
                    missing -> {
                        firstError = UploadUnverifiedException(
                            "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual."
                        )
                    }
                    remote != null && remote != bytesWritten -> {
                        val verifyError = IOException(
                            "Upload tidak lengkap: server menerima $remote dari $bytesWritten byte"
                        )
                        try {
                            connection.deleteFile(verifyPath)
                        } catch (deleteError: Throwable) {
                            verifyError.addSuppressed(deleteError)
                        }
                        firstError = verifyError
                    }
                }
            }
        } finally {
            if (ownsConnection) {
                try {
                    connection.close()
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t else firstError.addSuppressed(t)
                }
            }
        }
        if (firstError != null) {
            if (firstError is IOException) throw firstError
            throw IOException("Gagal menutup stream tulis FTP", firstError)
        }
    }

    /** Setelah abort/stall: soket sudah putus, jangan flush/QUIT/verifikasi; cukup bereskan dan lapor. */
    private fun closeAborted() {
        runCatching { out.close() }
        runCatching { if (ownsConnection) connection.close() }
        if (stalled) throw TransferStalledException(connection.dataTimeoutMs)
    }

    private companion object {
        const val TAG = "FtpOutputStream"
        val WATCHDOG = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ftp-write-watchdog").apply { isDaemon = true }
        }
    }
}
