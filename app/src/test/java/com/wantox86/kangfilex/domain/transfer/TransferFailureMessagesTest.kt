package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

class TransferFailureMessagesTest {

    @Test
    fun describeUploadUnverifiedAppendsManualCheckHintWhenMissing() {
        val error = UploadUnverifiedException("Upload belum terkonfirmasi di server.")
        assertEquals(
            "Upload belum terkonfirmasi di server. Periksa server secara manual.",
            TransferFailureMessages.describe(error)
        )
    }

    @Test
    fun describeUploadUnverifiedKeepsMessageWhenManualCheckHintPresent() {
        val message = "Berkas mungkin sudah masuk. Periksa server secara manual sebelum mengulang."
        val error = UploadUnverifiedException(message)
        assertEquals(message, TransferFailureMessages.describe(error))
    }

    @Test
    fun describeUploadUnverifiedUsesDefaultWhenMessageBlank() {
        val error = UploadUnverifiedException("   ")
        assertEquals(
            "Upload tidak dapat diverifikasi: berkas tidak ditemukan di server setelah diunggah. Periksa server secara manual.",
            TransferFailureMessages.describe(error)
        )
    }

    @Test
    fun describeUploadUnverifiedInCauseTakesPriorityOverOuterNetworkError() {
        val inner = UploadUnverifiedException("Ukuran tidak dapat diverifikasi")
        val outer = SocketException("Broken pipe").apply { initCause(inner) }
        assertEquals(
            "Ukuran tidak dapat diverifikasi Periksa server secara manual.",
            TransferFailureMessages.describe(outer)
        )
    }

    @Test
    fun describeVfsConnectionExceptionMapsTimeoutAndUnreachableToDisconnected() {
        val timeout = VfsConnectionException(ConnectionErrorKind.TIMEOUT)
        val unreachable = VfsConnectionException(ConnectionErrorKind.UNREACHABLE)

        assertEquals("Server terputus; transfer dibatalkan", TransferFailureMessages.describe(timeout))
        assertEquals("Server terputus; transfer dibatalkan", TransferFailureMessages.describe(unreachable))
    }

    @Test
    fun describeVfsConnectionExceptionAuthFailedUsesMessageOrDefault() {
        val custom = VfsConnectionException(ConnectionErrorKind.AUTH_FAILED, "Kredensial ditolak server")
        assertEquals("Kredensial ditolak server", TransferFailureMessages.describe(custom))

        val blank = VfsConnectionException(ConnectionErrorKind.AUTH_FAILED, "   ")
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.AUTH_FAILED),
            TransferFailureMessages.describe(blank)
        )
    }

    @Test
    fun describeNetworkDisconnectExceptionsReturnServerDisconnected() {
        assertEquals(
            "Server terputus; transfer dibatalkan",
            TransferFailureMessages.describe(SocketException("Connection reset"))
        )
        assertEquals(
            "Server terputus; transfer dibatalkan",
            TransferFailureMessages.describe(SocketTimeoutException("Read timed out"))
        )
        assertEquals(
            "Server terputus; transfer dibatalkan",
            TransferFailureMessages.describe(EOFException("Unexpected EOF"))
        )
    }

    @Test
    fun describeConnectionClosedBySimpleNameReturnsServerDisconnected() {
        class FakeConnectionClosedException : IOException("Connection closed without indication")

        val wrapped = IOException("Wrapper", FakeConnectionClosedException())
        assertEquals(
            "Server terputus; transfer dibatalkan",
            TransferFailureMessages.describe(wrapped)
        )
    }

    @Test
    fun describeFileNotFoundFormatsMessageAndHandlesBlank() {
        val withMessage = FileNotFoundException("/data/berkas.txt")
        assertEquals(
            "Berkas tidak ditemukan: /data/berkas.txt",
            TransferFailureMessages.describe(withMessage)
        )

        val empty = FileNotFoundException()
        assertEquals(
            "Berkas tidak ditemukan",
            TransferFailureMessages.describe(empty)
        )
    }

    @Test
    fun describeGenericMessageAndNullMessage() {
        val generic = IllegalStateException("Disk tujuan penuh")
        assertEquals("Disk tujuan penuh", TransferFailureMessages.describe(generic))

        val withNull = IOException(null as String?)
        assertEquals("kesalahan I/O", TransferFailureMessages.describe(withNull))
    }

    @Test
    fun describeCauseCycleDoesNotHang() {
        class CyclicException(msg: String) : IOException(msg) {
            var nextCause: Throwable? = null
            override val cause: Throwable?
                get() = nextCause
        }

        val first = CyclicException("Gagal siklus")
        val second = CyclicException("Penyebab siklus")
        first.nextCause = second
        second.nextCause = first

        assertEquals("Gagal siklus", TransferFailureMessages.describe(first))
    }

    @Test
    fun sanitizeHidesCredentialsAndNormalizesControlCharacters() {
        val raw = "Gagal akses\tftp://user:secret@host/x\ndan\nsmb://admin@192.168.1.5/share\u0000  "
        val sanitized = TransferFailureMessages.sanitize(raw)

        assertFalse(sanitized.contains("secret"))
        assertFalse(sanitized.contains("user"))
        assertFalse(sanitized.contains("admin"))
        assertTrue(sanitized.contains("ftp://***@host/x"))
        assertTrue(sanitized.contains("smb://***@192.168.1.5/share"))
        assertEquals("Gagal akses ftp://***@host/x dan smb://***@192.168.1.5/share", sanitized)
    }

    @Test
    fun truncateRespectsBoundaryAndSmallMax() {
        assertEquals("halo", TransferFailureMessages.truncate("halo", 4))
        assertEquals("halo", TransferFailureMessages.truncate("halo", 10))
        assertEquals("hal\u2026", TransferFailureMessages.truncate("halo dunia", 4))
        assertEquals("h\u2026", TransferFailureMessages.truncate("halo", 2))
        assertEquals("\u2026", TransferFailureMessages.truncate("halo", 1))
        assertEquals("\u2026", TransferFailureMessages.truncate("halo", 0))
        assertEquals("\u2026", TransferFailureMessages.truncate("halo", -5))
    }
}
