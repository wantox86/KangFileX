package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FtpOutputStreamVerificationTest {

    @Test
    fun closeSucceedsWithoutDeleteWhenRemoteSizeMatchesAllWriteOverloads() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { 12L }
        )
        val buffer = ByteArrayOutputStream()
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(buffer, events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/utuh.bin"
        )

        // Kombinasi ketiga overload write: 1 + 5 + 6 = 12 byte
        stream.write('A'.code)
        stream.write("BCDEF".toByteArray())
        stream.write("xxGHIJKLyy".toByteArray(), 2, 6)
        stream.close()

        assertEquals("ABCDEFGHIJKL", buffer.toString(Charsets.UTF_8.name()))
        assertEquals(listOf("/upload/utuh.bin"), connection.sizeRequestedPaths)
        assertTrue("deleteFile tidak boleh dipanggil saat ukuran cocok", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeThrowsDeletesPartialFileAndClosesOwnedConnectionWhenRemoteSizeSmaller() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { 16384L }
        )
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/terpotong.bin"
        )

        stream.write(payload)

        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("close() harus melempar IOException saat ukuran di server lebih kecil", thrown)
        assertFalse(
            "Mismatch ukuran harus melempar IOException biasa, bukan UploadUnverifiedException",
            thrown is UploadUnverifiedException
        )
        assertTrue(
            "Pesan error harus memuat jumlah byte server dan lokal, tetapi mendapat: ${thrown?.message}",
            thrown?.message?.contains("Upload tidak lengkap: server menerima 16384 dari 200000 byte") == true
        )
        assertEquals(listOf("/upload/terpotong.bin"), connection.deletedPaths)
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeSucceedsWithoutDeleteWhenServerDoesNotSupportSize() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { null }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/tanpa-size.bin"
        )

        stream.write("halo".toByteArray())
        stream.close()

        assertEquals(listOf("/upload/tanpa-size.bin"), connection.sizeRequestedPaths)
        assertTrue("deleteFile tidak boleh dipanggil saat SIZE tidak didukung", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeSucceedsAndSkipsVerificationWhenSizeThrowsIOException() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { throw IOException("koneksi terputus saat cek SIZE") }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/size-error.bin"
        )

        stream.write("data-sah".toByteArray())
        stream.close()

        assertEquals(listOf("/upload/size-error.bin"), connection.sizeRequestedPaths)
        assertTrue("deleteFile tidak boleh dipanggil saat SIZE melempar IOException", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeExecutesFlushPrepareDataCloseDelegateCloseAndCompleteInOrder() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { 4L }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/urutan.bin"
        )

        stream.write("1234".toByteArray())
        stream.close()

        assertEquals(
            listOf(
                "delegate.flush",
                "prepareDataClose",
                "delegate.close",
                "completePendingCommand",
                "size:/upload/urutan.bin",
                "connection.close"
            ),
            events
        )
    }

    @Test
    fun closeThrowsAndSkipsSizeWhenCompletePendingCommandReturnsFalse() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = false,
            sizeProvider = { 5L }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/gagal-226.bin"
        )

        stream.write("12345".toByteArray())

        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }

        assertEquals("Upload FTP gagal diselesaikan server", thrown?.message)
        assertTrue("size tidak boleh dipanggil bila completePendingCommand false", connection.sizeRequestedPaths.isEmpty())
        assertTrue("deleteFile tidak boleh dipanggil bila completePendingCommand false", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeThrowsUnverifiableWithoutDeleteWhenSizeThrowsFileNotFound() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { path -> throw FileNotFoundException("File tidak ditemukan di server: $path") }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/hilang.bin"
        )

        stream.write("data-hilang".toByteArray())

        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("close() harus melempar UploadUnverifiedException saat file tidak ditemukan di server", thrown)
        assertTrue(
            "Exception harus bertipe UploadUnverifiedException, tetapi mendapat: ${thrown?.javaClass?.name}",
            thrown is UploadUnverifiedException
        )
        assertEquals(
            "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual.",
            thrown?.message
        )
        assertTrue("deleteFile tidak boleh dipanggil saat file tidak ditemukan di server", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeThrowsAndDeletesWhenRemoteSizeZeroAndBytesWrittenPositive() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { 0L }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/kosong-mismatch.bin"
        )

        stream.write("1234567890".toByteArray())

        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("close() harus melempar IOException saat remote 0 byte tetapi ditulis > 0 byte", thrown)
        assertFalse(
            "Mismatch ukuran harus melempar IOException biasa, bukan UploadUnverifiedException",
            thrown is UploadUnverifiedException
        )
        assertEquals(
            "Upload tidak lengkap: server menerima 0 dari 10 byte",
            thrown?.message
        )
        assertEquals(listOf("/upload/kosong-mismatch.bin"), connection.deletedPaths)
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun closeSucceedsWithoutDeleteWhenZeroByteUploadMatchesZeroRemoteSize() {
        val events = mutableListOf<String>()
        val connection = VerifyingFtpConnection(
            events = events,
            completeResult = true,
            sizeProvider = { 0L }
        )
        val stream = FtpOutputStream(
            delegate = recordingOutputStream(ByteArrayOutputStream(), events),
            connection = connection,
            ownsConnection = true,
            path = "/upload/kosong-sah.bin"
        )

        stream.close()

        assertEquals(listOf("/upload/kosong-sah.bin"), connection.sizeRequestedPaths)
        assertTrue("deleteFile tidak boleh dipanggil saat upload sah 0 byte cocok", connection.deletedPaths.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    private fun recordingOutputStream(
        backing: ByteArrayOutputStream,
        events: MutableList<String>
    ): OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            backing.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            backing.write(b, off, len)
        }

        override fun flush() {
            events.add("delegate.flush")
            backing.flush()
        }

        override fun close() {
            events.add("delegate.close")
            backing.close()
        }
    }

    private class VerifyingFtpConnection(
        private val events: MutableList<String>,
        private val completeResult: Boolean,
        private val sizeProvider: (String) -> Long?
    ) : FtpConnection {
        val sizeRequestedPaths = mutableListOf<String>()
        val deletedPaths = mutableListOf<String>()
        var closeCount: Int = 0
            private set

        override fun isAlive(): Boolean = true
        override fun list(path: String): List<FtpEntry> = emptyList()
        override fun exists(path: String): Boolean = false
        override fun mkdir(path: String) {}

        override fun deleteFile(path: String) {
            deletedPaths.add(path)
            events.add("deleteFile:$path")
        }

        override fun removeDir(path: String) {}
        override fun rename(oldPath: String, newPath: String) {}
        override fun retrieveStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun storeStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()

        override fun prepareDataClose() {
            events.add("prepareDataClose")
        }

        override fun completePendingCommand(): Boolean {
            events.add("completePendingCommand")
            return completeResult
        }

        override fun size(path: String): Long? {
            sizeRequestedPaths.add(path)
            events.add("size:$path")
            return sizeProvider(path)
        }

        override fun close() {
            closeCount++
            events.add("connection.close")
        }
    }
}
