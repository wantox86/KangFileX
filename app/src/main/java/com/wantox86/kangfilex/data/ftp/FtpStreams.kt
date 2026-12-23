package com.wantox86.kangfilex.data.ftp

import android.util.Log
import com.wantox86.kangfilex.domain.vfs.AbortExecutor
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
import java.util.concurrent.ScheduledThreadPoolExecutor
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
        val result = try {
            block()
        } catch (e: SocketTimeoutException) {
            // Server diam melewati batas: koneksi dianggap mati, jangan tunggu balasan kontrol lagi.
            aborted = true
            runCatching { connection.abort() }
            throw TransferStalledException(connection.dataTimeoutMs, e)
        }
        // Soket yang di-shutdown membuat read mengembalikan EOF; jangan sampai dianggap file selesai.
        if (aborted) throw IOException("Transfer FTP diputus")
        return result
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

    /** `true` bila kegagalan sudah dilempar ke pemanggil; bila belum, close() setelah abort WAJIB melempar. */
    @Volatile
    private var failureReported = false

    /** Nanotime awal write yang sedang berjalan; 0 = tidak ada write blocking. */
    @Volatile
    private var writeStartNanos = 0L

    private val timeoutMs = connection.dataTimeoutMs

    /** Putus paksa dari thread lain (Cancel): write yang sedang blocking lepas dengan exception. */
    override fun abort() {
        aborted = true
        connection.abort()
    }

    /**
     * Soket data tidak punya timeout tulis; tiap write dipantau timer sekali jalan yang dibatalkan saat write
     * selesai, jadi tidak ada tugas yang tertinggal walau stream tidak pernah di-close.
     */
    private inline fun guardedWrite(block: () -> Unit) {
        val start = System.nanoTime()
        writeStartNanos = start
        val timer = WATCHDOG.schedule({
            if (writeStartNanos == start && !aborted) {
                stalled = true
                aborted = true
                // abort bisa blocking; jangan menahan watchdog stream lain.
                AbortExecutor.execute { connection.abort() }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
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
            }
            // Soket yang diputus bisa membuat write/close kembali "normal": data tidak boleh dianggap terkirim.
            if (stalled) throw TransferStalledException(connection.dataTimeoutMs)
            if (aborted) throw IOException("Transfer FTP diputus")
        } catch (e: IOException) {
            failureReported = true
            throw e
        } finally {
            writeStartNanos = 0L
            timer.cancel(false)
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

    override fun flush() {
        guardedWrite { out.flush() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (aborted) {
            closeAborted()
            return
        }
        var firstError: Throwable? = null
        try {
            // flush/close juga menulis ke soket data (TLS menguras antrean), jadi ikut dipantau watchdog.
            try {
                guardedWrite { out.flush() }
            } catch (t: Throwable) {
                firstError = t
            }
            runCatching { connection.prepareDataClose() }
            try {
                guardedWrite { out.close() }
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
        if (!failureReported) throw IOException("Upload FTP diputus sebelum selesai")
    }

    internal companion object {
        private const val TAG = "FtpOutputStream"
        private val WATCHDOG = ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "ftp-write-watchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /** Jumlah timer write yang masih terjadwal (untuk tes kebocoran). */
        val pendingWatchdogTasks: Int get() = WATCHDOG.queue.size
    }
}
