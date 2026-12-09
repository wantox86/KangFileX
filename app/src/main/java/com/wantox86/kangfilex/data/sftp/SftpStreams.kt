package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Stream baca SFTP; menutup kanal terdedikasi miliknya saat [close]. */
class SftpInputStream(
    delegate: InputStream,
    private val channel: SftpChannel
) : FilterInputStream(delegate) {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var firstError: Throwable? = null
        try {
            super.close()
        } catch (t: Throwable) {
            firstError = t
        }
        try {
            channel.close()
        } catch (t: Throwable) {
            if (firstError == null) firstError = t else firstError.addSuppressed(t)
        }
        if (firstError != null) {
            if (firstError is IOException) throw firstError
            throw IOException("Gagal menutup stream baca SFTP", firstError)
        }
    }
}

/**
 * Stream tulis SFTP ke kanal terdedikasi. Menulis langsung ke [path] (tanpa file sementara); semantik sama dengan
 * FTP/SMB: bila upload dibatalkan/gagal di tengah, file parsial dibersihkan oleh pemanggil
 * (`TransferEngine.processFile` memanggil `delete` di blok `NonCancellable`).
 *
 * Saat [close] setelah semua byte tertulis tanpa galat, ukuran remote diverifikasi lewat `stat`:
 *  - ukuran berbeda -> hapus best-effort + [IOException] ("Upload tidak lengkap");
 *  - file tak ditemukan -> [UploadUnverifiedException] (tanpa menghapus apa pun);
 *  - stat gagal karena hal lain -> verifikasi dilewati.
 * Bila ada galat tulis sebelumnya, verifikasi dilewati dan file parsial dibiarkan untuk dibersihkan pemanggil.
 */
class SftpOutputStream(
    delegate: OutputStream,
    private val channel: SftpChannel,
    private val path: String
) : FilterOutputStream(delegate) {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var bytesWritten: Long = 0L

    @Volatile
    private var writeFailed = false

    override fun write(b: Int) {
        try {
            out.write(b)
        } catch (t: Throwable) {
            writeFailed = true
            throw t
        }
        bytesWritten++
    }

    override fun write(b: ByteArray) = write(b, 0, b.size)

    override fun write(b: ByteArray, off: Int, len: Int) {
        try {
            out.write(b, off, len)
        } catch (t: Throwable) {
            writeFailed = true
            throw t
        }
        bytesWritten += len
    }

    override fun flush() {
        try {
            out.flush()
        } catch (t: Throwable) {
            writeFailed = true
            throw t
        }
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
            try {
                out.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            if (firstError == null && !writeFailed) {
                firstError = verify()
            }
        } finally {
            try {
                channel.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        if (firstError != null) {
            if (firstError is IOException) throw firstError
            throw IOException("Gagal menutup stream tulis SFTP", firstError)
        }
    }

    private fun verify(): Throwable? {
        var missing = false
        var checkFailed = false
        val remote = try {
            channel.size(path)
        } catch (_: FileNotFoundException) {
            missing = true
            null
        } catch (_: Throwable) {
            // Gagal memeriksa ukuran (selain 'tidak ditemukan') BUKAN berarti lolos: tandai tak terverifikasi.
            checkFailed = true
            null
        }
        return when {
            checkFailed -> UploadUnverifiedException(
                "Upload tidak dapat diverifikasi: gagal memeriksa ukuran file di server setelah diunggah. Periksa server secara manual."
            )
            missing -> UploadUnverifiedException(
                "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual."
            )
            remote != null && remote != bytesWritten -> {
                val err = IOException("Upload tidak lengkap: server menerima $remote dari $bytesWritten byte")
                try {
                    channel.deleteFile(path)
                } catch (d: Throwable) {
                    err.addSuppressed(d)
                }
                err
            }
            else -> null
        }
    }
}
