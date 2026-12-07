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
            "Berkas tidak ditemukan: berkas.txt",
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
    fun sanitizeHidesPasswordContainingSlashInSchemeUrl() {
        val sanitized = TransferFailureMessages.sanitize("ftp://user:pa/ss@host/x")
        assertEquals("ftp://***@host/x", sanitized)
        assertFalse(sanitized.contains("pa/ss"))
    }

    @Test
    fun sanitizeHidesBareUserPasswordWithoutScheme() {
        val sanitized = TransferFailureMessages.sanitize("Gagal login user:hunter2@host")
        assertFalse(sanitized.contains("hunter2"))
    }

    @Test
    fun sanitizeHidesSecretPairs() {
        val inputs = listOf(
            "password=hunter2" to "hunter2",
            "Password: hunter2" to "hunter2",
            "token=abc123" to "abc123",
            "api_key=abc" to "abc",
            "secret: xyz" to "xyz"
        )
        for ((input, value) in inputs) {
            val sanitized = TransferFailureMessages.sanitize(input)
            assertTrue(sanitized, sanitized.contains("***"))
            assertFalse(sanitized, sanitized.contains(value))
        }
    }

    @Test
    fun sanitizeHidesAuthorizationHeaders() {
        val bearer = TransferFailureMessages.sanitize("Authorization: Bearer abc123def")
        assertFalse(bearer.contains("abc123def"))
        assertFalse(bearer.contains("Bearer"))
        val basic = TransferFailureMessages.sanitize("Authorization: Basic dXNlcjpwdw==")
        assertFalse(basic.contains("dXNlcjpwdw"))
        assertFalse(basic.contains("Basic"))
    }

    @Test
    fun sanitizeHidesUserNamesInAuthMessages() {
        assertFalse(TransferFailureMessages.sanitize("Authentication failed for 'alice'").contains("alice"))
        assertEquals(
            "Authentication failed for ***",
            TransferFailureMessages.sanitize("Authentication failed for 'alice'")
        )
        assertFalse(TransferFailureMessages.sanitize("USER alice").contains("alice"))
        assertEquals("USER ***", TransferFailureMessages.sanitize("USER alice"))
    }

    @Test
    fun sanitizeLeavesNormalMessagesUnchanged() {
        val messages = listOf(
            "Server terputus; transfer dibatalkan",
            "Berkas foto@2x.png gagal diunggah",
            "Gagal: password salah",
            "bypass=1",
            "Gagal: foto@2x.png",
            "laporan-\u00E9t\u00E9-\u65E5\u672C\u8A9E.pdf",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67.png"
        )
        for (message in messages) {
            assertEquals(message, TransferFailureMessages.sanitize(message))
        }
    }

    @Test
    fun sanitizeRemovesBidiAndInvisibleFormatChars() {
        assertEquals("evilfdp.exe", TransferFailureMessages.sanitize("evil\u202Efdp.exe"))
        assertEquals("ab", TransferFailureMessages.sanitize("a\u200Eb"))
        assertEquals("ab", TransferFailureMessages.sanitize("a\u2066b"))
        assertEquals("ab", TransferFailureMessages.sanitize("a\u061Cb"))
        assertEquals("ab", TransferFailureMessages.sanitize("a\u200Bb"))
        // Perubahan disengaja (M3): ZWJ diapit alnum ASCII dihapus untuk mencegah bypass sensor kredensial
        assertEquals("ab", TransferFailureMessages.sanitize("a\u200Db"))
        assertEquals("\u00E9\u200D\u00E9", TransferFailureMessages.sanitize("\u00E9\u200D\u00E9"))
    }

    @Test
    fun truncateDoesNotLeaveLoneHighSurrogate() {
        // indeks: a0 b1 high2 low3 c4 d5; max=4 -> end=3, text[2] high surrogate -> end=2
        val result = TransferFailureMessages.truncate("ab\uD83D\uDE00cd", 4)
        assertEquals("ab\u2026", result)
        assertEquals(true, result.dropLast(1).lastOrNull()?.let { !Character.isHighSurrogate(it) })
    }

    @Test
    fun truncateDropsDanglingZwj() {
        assertEquals("ab\u2026", TransferFailureMessages.truncate("ab\u200Dcdef", 4))
    }

    @Test
    fun describeFileNotFoundMapsReasonsAndShowsNameOnly() {
        val denied = TransferFailureMessages.describe(
            FileNotFoundException("/sdcard/a/b.txt (Permission denied)")
        )
        assertEquals("Izin akses ditolak: b.txt", denied)
        assertFalse(denied.contains("/sdcard"))
        assertEquals(
            "Ruang penyimpanan penuh",
            TransferFailureMessages.describe(FileNotFoundException("/sdcard/a/b.txt (No space left on device)"))
        )
        assertEquals(
            "Penyimpanan hanya-baca",
            TransferFailureMessages.describe(FileNotFoundException("/sdcard/a/b.txt (Read-only file system)"))
        )
        assertEquals(
            "Berkas tidak ditemukan: z.bin",
            TransferFailureMessages.describe(FileNotFoundException("/x/y/z.bin (No such file or directory)"))
        )
    }

    @Test
    fun describeFallbackSanitizesRawMessage() {
        val result = TransferFailureMessages.describe(
            IllegalStateException("gagal password=hunter2 untuk ftp://u:p@h/x")
        )
        assertFalse(result.contains("hunter2"))
        assertFalse(result.contains("u:p"))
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

    @Test(timeout = 5000)
    fun sanitizeCompletesQuicklyOnAdversarialLongInputs() {
        val inputs = listOf(
            "a".repeat(100000),
            "a.".repeat(50000),
            "a:".repeat(50000),
            "@".repeat(100000),
            "pass ".repeat(20000),
            "http://".repeat(14000)
        )
        for (input in inputs) {
            val startNs = System.nanoTime()
            val sanitized = TransferFailureMessages.sanitize(input)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("sanitize terlalu lambat: ${elapsedMs}ms", elapsedMs < 2_000L)
            assertTrue("hasil terlalu panjang: ${sanitized.length}", sanitized.length <= 4097)
            assertTrue("hasil harus berakhir elipsis", sanitized.endsWith("\u2026"))
        }
    }

    @Test
    fun sanitizeCapsLongInputAndPreservesShortInput() {
        val longInput = "x".repeat(5000)
        val capped = TransferFailureMessages.sanitize(longInput)
        assertEquals(4097, capped.length)
        assertTrue(capped.endsWith("\u2026"))

        val surrogateBoundary = "a".repeat(4095) + "\uD83D\uDE00" + "b".repeat(100)
        val surrogateCapped = TransferFailureMessages.sanitize(surrogateBoundary)
        assertEquals(4096, surrogateCapped.length)
        assertTrue(surrogateCapped.endsWith("\u2026"))
        assertFalse(Character.isHighSurrogate(surrogateCapped[surrogateCapped.length - 2]))

        val shortInput = "Pesan pendek biasa"
        assertEquals(shortInput, TransferFailureMessages.sanitize(shortInput))

        val exactBoundary = "z".repeat(4096)
        assertEquals(exactBoundary, TransferFailureMessages.sanitize(exactBoundary))
    }

    @Test
    fun sanitizeHidesExtendedSecretPairsAndQuotedValues() {
        assertEquals("access_token=***", TransferFailureMessages.sanitize("access_token=abc"))
        assertEquals("client_secret=***", TransferFailureMessages.sanitize("client_secret=xyz"))
        assertEquals("refresh_token=***", TransferFailureMessages.sanitize("refresh_token: abc123"))
        assertEquals("X-Api-Key=***", TransferFailureMessages.sanitize("X-Api-Key: secret123"))

        val json = TransferFailureMessages.sanitize("{\"password\":\"abc\"}")
        assertFalse(json, json.contains("abc"))
        assertTrue(json, json.contains("password"))
        assertTrue(json, json.contains("***"))

        val quotedSpace = TransferFailureMessages.sanitize("password=\"a b\"")
        assertEquals("password=***", quotedSpace)
        assertFalse(quotedSpace, quotedSpace.contains("a b"))
        assertFalse(quotedSpace, quotedSpace.contains("b\""))

        assertEquals(
            "Gagal menyalin 'password=***': Tidak bisa menulis file ke server (553)",
            TransferFailureMessages.sanitize(
                "Gagal menyalin 'password=hunter2.txt': Tidak bisa menulis file ke server (553)"
            )
        )
        assertEquals(
            "Gagal menyalin 'api_key=***': Tidak bisa menulis file ke server (553)",
            TransferFailureMessages.sanitize(
                "Gagal menyalin 'api_key=zzz999.txt': Tidak bisa menulis file ke server (553)"
            )
        )

        assertEquals("password=*** word", TransferFailureMessages.sanitize("password: p@ss word"))
        assertEquals("password=***", TransferFailureMessages.sanitize("password:p@ss"))

        val quotedAuth = TransferFailureMessages.sanitize("{\"Authorization\": \"Bearer secret_tok\"}")
        assertFalse(quotedAuth, quotedAuth.contains("secret_tok"))
        assertFalse(quotedAuth, quotedAuth.contains("Bearer"))
        assertTrue(quotedAuth, quotedAuth.contains("Authorization=***"))
    }

    @Test
    fun sanitizeDoesNotOverMaskNonSecretWords() {
        val benign = listOf(
            "password.txt",
            "bypass=1",
            "Gagal: password salah",
            "passenger=3"
        )
        for (message in benign) {
            assertEquals(message, TransferFailureMessages.sanitize(message))
        }
    }

    @Test
    fun sanitizeStripsInvisibleBypassCharsWhilePreservingEmojiAndPersian() {
        val bypassInputs = listOf(
            "pass\u00ADword=abc",
            "pass\u2061word=abc",
            "pass\u206Aword=abc",
            "pass\u180Eword=abc",
            "pass\u200Dword=abc",
            "pass\u200Cword=abc"
        )
        for (input in bypassInputs) {
            val sanitized = TransferFailureMessages.sanitize(input)
            assertFalse(sanitized, sanitized.contains("abc"))
            assertEquals("password=***", sanitized)
        }

        val familyEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertEquals(familyEmoji, TransferFailureMessages.sanitize(familyEmoji))

        val persian = "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645"
        assertEquals(persian, TransferFailureMessages.sanitize(persian))

        val nonAsciiZwj = "\u03B1\u200D\u03B2"
        assertEquals(nonAsciiZwj, TransferFailureMessages.sanitize(nonAsciiZwj))
    }
}
