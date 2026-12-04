package com.wantox86.kangfilex.data.ftp

import android.util.Log
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class FtpInputStream(
    delegate: InputStream,
    private val connection: FtpConnection,
    private val ownsConnection: Boolean
) : FilterInputStream(delegate) {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var reachedEof = false

    override fun read(): Int {
        val result = `in`.read()
        if (result == -1) reachedEof = true
        return result
    }

    override fun read(b: ByteArray): Int {
        val result = `in`.read(b)
        if (result == -1) reachedEof = true
        return result
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val result = `in`.read(b, off, len)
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
                firstError = t
            }
            val completedOk = try {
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
) : FilterOutputStream(delegate) {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var bytesWritten: Long = 0L

    override fun write(b: Int) {
        out.write(b)
        bytesWritten++
    }

    override fun write(b: ByteArray) {
        out.write(b)
        bytesWritten += b.size
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        bytesWritten += len
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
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
                val remote = try {
                    connection.size(verifyPath)
                } catch (t: Throwable) {
                    runCatching {
                        Log.w(TAG, "Gagal memverifikasi ukuran file setelah upload", t)
                    }
                    null
                }
                if (remote != null && remote != bytesWritten) {
                    runCatching { connection.deleteFile(verifyPath) }
                    firstError = IOException(
                        "Upload tidak lengkap: server menerima $remote dari $bytesWritten byte"
                    )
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

    private companion object {
        const val TAG = "FtpOutputStream"
    }
}
