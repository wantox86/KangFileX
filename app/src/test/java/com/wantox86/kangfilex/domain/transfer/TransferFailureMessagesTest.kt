package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.apache.commons.net.ftp.FTPConnectionClosedException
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

    private class RenamedByR8(message: String) : FTPConnectionClosedException(message)

    @Test
    fun describeRenamedFtpConnectionClosedSubclassReturnsServerDisconnected() {
        // Simulasi R8 me-rename kelas pustaka: nama kelas tidak boleh menentukan hasil.
        assertEquals(
            "Server terputus; transfer dibatalkan",
            TransferFailureMessages.describe(IOException("Wrapper", RenamedByR8("closed")))
        )
    }

    @Test
    fun describeRealFtpConnectionClosedExceptionReturnsServerDisconnected() {
        // Harus lewat `is` pada kelas commons-net asli, bukan nama kelas (R8 me-rename di release).
        val wrapped = IOException("Wrapper", FTPConnectionClosedException("Connection closed without indication"))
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

    @Test
    fun describeFileNotFoundHandlesAndroidEnoentEaccesAndEio() {
        assertEquals(
            "Berkas tidak ditemukan: x.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/storage/emulated/0/x.txt: open failed: ENOENT (No such file or directory)")
            )
        )
        assertEquals(
            "Izin akses ditolak: x.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/storage/emulated/0/x.txt: open failed: EACCES (Permission denied)")
            )
        )
        assertEquals(
            "Kesalahan I/O (disk/penyimpanan) saat memproses: x.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/storage/emulated/0/x.txt: close failed: EIO (I/O error)")
            )
        )
        assertEquals(
            "Kesalahan I/O (disk/penyimpanan)",
            TransferFailureMessages.describe(
                FileNotFoundException(": close failed: EIO (I/O error)")
            )
        )
        assertEquals(
            "Berkas tidak ditemukan: meio.txt",
            TransferFailureMessages.describe(FileNotFoundException("/data/meio.txt"))
        )
    }

    @Test
    fun describeFileNotFoundStripsInternalDuplicatePrefix() {
        assertEquals(
            "Berkas tidak ditemukan: a.txt",
            TransferFailureMessages.describe(FileNotFoundException("File tidak ditemukan: a.txt"))
        )
        assertEquals(
            "Berkas tidak ditemukan: a.txt",
            TransferFailureMessages.describe(FileNotFoundException("Berkas tidak ditemukan: a.txt"))
        )
        assertEquals(
            "Berkas tidak ditemukan: a.txt",
            TransferFailureMessages.describe(FileNotFoundException("berkas tidak ditemukan: /storage/emulated/0/a.txt"))
        )
    }

    @Test
    fun truncateNamePreservesExtensionAndHandlesShortNames() {
        val longName210 = "a".repeat(206) + ".mp4"
        val truncated210 = TransferFailureMessages.truncateName(longName210)
        assertTrue("panjang harus <= 80: ${truncated210.length}", truncated210.length <= 80)
        assertTrue(truncated210.contains("\u2026"))
        assertTrue(truncated210.endsWith(".mp4"))

        val longName204 = "a".repeat(200) + ".mp4"
        val truncated204 = TransferFailureMessages.truncateName(longName204)
        assertTrue("panjang harus <= 80: ${truncated204.length}", truncated204.length <= 80)
        assertTrue(truncated204.contains("\u2026"))
        assertTrue(truncated204.endsWith(".mp4"))

        val exact80 = "a".repeat(80)
        assertEquals(exact80, TransferFailureMessages.truncateName(exact80))
        assertEquals("dokumen.pdf", TransferFailureMessages.truncateName("dokumen.pdf"))

        val patterned = "abcdef" + "m".repeat(100) + "xyz.txt"
        val truncatedPatterned = TransferFailureMessages.truncateName(patterned)
        assertTrue(truncatedPatterned.length <= 80)
        assertTrue(truncatedPatterned.startsWith("abcdef"))
        assertTrue(truncatedPatterned.contains("\u2026"))
        assertTrue(truncatedPatterned.endsWith("xyz.txt"))

        assertEquals("abcde\u2026", TransferFailureMessages.truncateName("abcdefghij.txt", 6))
    }

    @Test
    fun truncateNameDoesNotLeaveLoneSurrogatesAtBoundary() {
        val cases = listOf(
            "a".repeat(76) + "\uD83D\uDE00".repeat(5) + ".txt",
            "a".repeat(70) + "\uD83D\uDE00".repeat(10) + ".txt",
            "a".repeat(75) + "\uD83D\uDE00".repeat(5) + "x.txt"
        )
        for (input in cases) {
            val result = TransferFailureMessages.truncateName(input)
            assertTrue("panjang harus <= 80: ${result.length}", result.length <= 80)
            assertTrue(result.contains("\u2026"))
            assertTrue(result.endsWith(".txt"))
            assertNoLoneSurrogates(result)
        }
    }

    @Test
    fun describeFileNotFoundTruncatesLongFileName() {
        val longName = "a".repeat(206) + ".mp4"
        val result = TransferFailureMessages.describe(
            FileNotFoundException("/storage/emulated/0/$longName: open failed: ENOENT (No such file or directory)")
        )
        assertTrue(result.startsWith("Berkas tidak ditemukan: "))
        val displayedName = result.removePrefix("Berkas tidak ditemukan: ")
        assertTrue("nama terpotong harus <= 80: ${displayedName.length}", displayedName.length <= 80)
        assertTrue(displayedName.contains("\u2026"))
        assertTrue(displayedName.endsWith(".mp4"))
    }

    @Test
    fun sanitizeHidesQuotedSecretWithEscapedQuotes() {
        val pair = TransferFailureMessages.sanitize("\"token\": \"a\\\"b\"")
        assertEquals("\"token\"=***", pair)
        assertTrue(pair, pair.contains("\"token\"=***"))
        assertFalse(pair, pair.contains("b\""))
        assertFalse(pair, pair.contains("b"))
        assertFalse(pair, pair.contains("a\\"))

        val jsonUnique = TransferFailureMessages.sanitize("{\"token\": \"a\\\"SECRETTAIL\"}")
        assertEquals("{\"token\"=***}", jsonUnique)
        assertTrue(jsonUnique, jsonUnique.contains("\"token\"=***"))
        assertFalse(jsonUnique, jsonUnique.contains("SECRETTAIL"))
        assertFalse(jsonUnique, jsonUnique.contains("a\\"))

        val doubleQuoted = TransferFailureMessages.sanitize("password=\"a\\\"b c\" tail")
        assertEquals("password=*** tail", doubleQuoted)

        val doubleQuotedUnique = TransferFailureMessages.sanitize("password=\"a\\\"SECRETTAIL c\" tail")
        assertEquals("password=*** tail", doubleQuotedUnique)
        assertFalse(doubleQuotedUnique, doubleQuotedUnique.contains("SECRETTAIL"))
        assertFalse(doubleQuotedUnique, doubleQuotedUnique.contains("a\\"))

        val singleQuoted = TransferFailureMessages.sanitize("pwd='x\\'y z' tail")
        assertEquals("pwd=*** tail", singleQuoted)
        assertFalse(singleQuoted, singleQuoted.contains("y"))
        assertFalse(singleQuoted, singleQuoted.contains("z"))
        assertFalse(singleQuoted, singleQuoted.contains("x\\"))

        val singleQuotedUnique = TransferFailureMessages.sanitize("pwd='x\\'SECRETTAIL z' tail")
        assertEquals("pwd=*** tail", singleQuotedUnique)
        assertFalse(singleQuotedUnique, singleQuotedUnique.contains("SECRETTAIL"))
        assertFalse(singleQuotedUnique, singleQuotedUnique.contains("x\\"))
    }

    @Test
    fun sanitizeFailsClosedOnUnclosedQuotedSecret() {
        val unclosedDouble = TransferFailureMessages.sanitize("password=\"abc def")
        assertEquals("password=***", unclosedDouble)
        assertFalse(unclosedDouble, unclosedDouble.contains("abc"))
        assertFalse(unclosedDouble, unclosedDouble.contains("def"))

        val unclosedSingle = TransferFailureMessages.sanitize("pwd='abc def")
        assertEquals("pwd=***", unclosedSingle)
        assertFalse(unclosedSingle, unclosedSingle.contains("abc"))
        assertFalse(unclosedSingle, unclosedSingle.contains("def"))
    }

    @Test(timeout = 3000)
    fun sanitizeHandlesLongEscapedQuotedSecretsWithoutBacktracking() {
        val unclosed = "password=\"" + "\\\"".repeat(2000)
        val unclosedResult = TransferFailureMessages.sanitize(unclosed)
        assertEquals("password=***", unclosedResult)
        assertFalse(unclosedResult, unclosedResult.contains("\\\""))

        val closed = "password=\"" + "\\\"".repeat(2000) + "\" tail"
        val closedResult = TransferFailureMessages.sanitize(closed)
        assertEquals("password=*** tail", closedResult)
        assertFalse(closedResult, closedResult.contains("\\\""))
    }

    @Test
    fun sanitizeHidesLongUrlAndBareUserinfo() {
        val longUrl = TransferFailureMessages.sanitize("http://user:" + "p".repeat(700) + "@host/x")
        assertEquals("http://***@host/x", longUrl)
        assertTrue(longUrl, longUrl.contains("***@host/x"))
        assertFalse(longUrl, longUrl.contains("ppp"))
        assertFalse(longUrl, longUrl.contains("user:"))

        val longBare = TransferFailureMessages.sanitize("name:" + "q".repeat(300) + "@host")
        assertEquals("***@host", longBare)
        assertFalse(longBare, longBare.contains("qqq"))
        assertFalse(longBare, longBare.contains("name:"))
    }

    @Test(timeout = 3000)
    fun sanitizeCompletesQuicklyOnAdversarialColonPairs4096() {
        val result = TransferFailureMessages.sanitize("a:".repeat(2048))
        assertTrue(result.length <= 4096)
    }

    @Test(timeout = 3000)
    fun sanitizeCompletesQuicklyOnAdversarialLongSchemeWithoutAt4096() {
        val result = TransferFailureMessages.sanitize("http://" + "a".repeat(4000))
        assertTrue(result.length <= 4096)
    }

    @Test(timeout = 3000)
    fun sanitizeCompletesQuicklyOnAdversarialAtSigns4096() {
        val result = TransferFailureMessages.sanitize("@".repeat(4096))
        assertTrue(result.length <= 4096)
    }

    @Test(timeout = 3000)
    fun sanitizeCompletesQuicklyOnAdversarialRepeatedSchemes4096() {
        val result = TransferFailureMessages.sanitize("http://".repeat(585))
        assertTrue(result.length <= 4096)
    }

    @Test(timeout = 3000)
    fun sanitizeHidesVeryLongSchemeUserinfo4096() {
        val result = TransferFailureMessages.sanitize("http://" + "a".repeat(4000) + "@h")
        assertEquals("http://***@h", result)
        assertFalse(result, result.contains("aaaa"))
    }

    @Test
    fun describeFileNotFoundClassifiesTailOnlyAndPreservesColonsInName() {
        assertEquals(
            "Berkas tidak ditemukan: eio.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/storage/emulated/0/Download/eio.txt: open failed: ENOENT (No such file or directory)")
            )
        )
        assertEquals(
            "Berkas tidak ditemukan: Report: FINAL.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/sdcard/Report: FINAL.txt: open failed: ENOENT (No such file or directory)")
            )
        )
        assertEquals(
            "Berkas tidak ditemukan: ioerror close failed.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/sdcard/ioerror close failed.txt: open failed: ENOENT (No such file or directory)")
            )
        )
        assertEquals(
            "Izin akses ditolak: Report: FINAL.txt",
            TransferFailureMessages.describe(
                FileNotFoundException("/sdcard/Report: FINAL.txt (Permission denied)")
            )
        )
        assertEquals(
            "Berkas tidak ditemukan: eio.txt",
            TransferFailureMessages.describe(FileNotFoundException("/data/eio.txt"))
        )
        assertEquals(
            "Berkas tidak ditemukan: close failed.txt",
            TransferFailureMessages.describe(FileNotFoundException("/data/close failed.txt"))
        )

        val noPath = FileNotFoundException("open failed: ENOENT (No such file or directory)")
        assertEquals("Berkas tidak ditemukan", TransferFailureMessages.describe(noPath))
        assertEquals(
            "Berkas tidak ditemukan: k.txt",
            TransferFailureMessages.describe(noPath, contextName = "k.txt")
        )
    }

    @Test
    fun describeMapsAndroidIoExceptionsAndFallsBackOnUnknown() {
        val closeEio = IOException("close failed: EIO (I/O error)")
        val withContext = TransferFailureMessages.describe(closeEio, contextName = "big300.bin")
        assertEquals("Kesalahan I/O (disk/penyimpanan) saat memproses: big300.bin", withContext)
        assertFalse(withContext.contains("close failed"))
        assertFalse(withContext.contains("EIO"))

        val withoutContext = TransferFailureMessages.describe(closeEio)
        assertEquals("Kesalahan I/O (disk/penyimpanan)", withoutContext)
        assertFalse(withoutContext.contains("close failed"))
        assertFalse(withoutContext.contains("EIO"))

        assertEquals(
            "Ruang penyimpanan penuh",
            TransferFailureMessages.describe(IOException("write failed: ENOSPC (No space left on device)"))
        )
        assertEquals(
            "Izin akses ditolak: a.txt",
            TransferFailureMessages.describe(
                IOException("read failed: EACCES (Permission denied)"),
                contextName = "a.txt"
            )
        )
        assertEquals(
            "Penyimpanan hanya-baca",
            TransferFailureMessages.describe(IOException("write failed: EROFS (Read-only file system)"))
        )
        assertEquals(
            "Berkas tidak ditemukan",
            TransferFailureMessages.describe(IOException("open failed: ENOENT (No such file or directory)"))
        )

        class FakeErrnoException(msg: String) : Exception(msg)
        val wrappedErrno = IOException("Gagal membaca", FakeErrnoException("open failed: EIO (I/O error)"))
        assertEquals(
            "Kesalahan I/O (disk/penyimpanan)",
            TransferFailureMessages.describe(wrappedErrno)
        )
        assertEquals(
            "Kesalahan I/O (disk/penyimpanan) saat memproses: data.bin",
            TransferFailureMessages.describe(wrappedErrno, contextName = "data.bin")
        )

        val enospcWithPath = TransferFailureMessages.describe(
            IOException("/storage/emulated/0/Movies/v.mp4: write failed: ENOSPC (No space left on device)")
        )
        assertEquals("Ruang penyimpanan penuh", enospcWithPath)
        assertFalse(enospcWithPath.contains("/storage"))

        assertEquals(
            "Disk tujuan penuh",
            TransferFailureMessages.describe(IOException("Disk tujuan penuh"))
        )

        val longUnknown = TransferFailureMessages.describe(
            IOException("weird failure EPIPE-ish " + "x".repeat(5000))
        )
        assertTrue("hasil terlalu panjang: ${longUnknown.length}", longUnknown.length <= 4097)
        assertFalse(longUnknown.contains("x".repeat(5000)))
        assertEquals("kesalahan I/O", TransferFailureMessages.describe(IOException(null as String?)))
    }

    @Test
    fun describeCopyFailureDeduplicatesMatchingSourceName() {
        assertEquals(
            "Gagal menyalin 'stale.bin': Berkas tidak ditemukan",
            TransferFailureMessages.describeCopyFailure(
                FileNotFoundException("/storage/emulated/0/stale.bin: open failed: ENOENT (No such file or directory)"),
                "stale.bin"
            )
        )
        assertEquals(
            "Gagal menyalin 'big300.bin': Kesalahan I/O (disk/penyimpanan)",
            TransferFailureMessages.describeCopyFailure(
                IOException("close failed: EIO (I/O error)"),
                "big300.bin"
            )
        )
        assertEquals(
            "Gagal menyalin 'src.bin': Izin akses ditolak: other.bin",
            TransferFailureMessages.describeCopyFailure(
                FileNotFoundException("/d/other.bin (Permission denied)"),
                "src.bin"
            )
        )
        assertEquals(
            "Gagal menyalin 'f.txt': Disk tujuan penuh",
            TransferFailureMessages.describeCopyFailure(
                IOException("Disk tujuan penuh"),
                "f.txt"
            )
        )
    }

    @Test
    fun sanitizeMasksQuotedValueEndingWithBackslash() {
        assertEquals("password=***", TransferFailureMessages.sanitize("password=\"abc\\"))
        assertEquals("password=***", TransferFailureMessages.sanitize("password='abc\\"))
    }

    @Test
    fun sanitizeMasksQuotedValueWithBackslashBeforeLineSeparator() {
        val result = TransferFailureMessages.sanitize("password=\"ab\\\u2028cd\" tail")
        assertEquals("password=*** tail", result)
        assertFalse(result.contains("cd"))
        assertEquals("password=*** tail", TransferFailureMessages.sanitize("password=\"ab cd\" tail"))
    }

    @Test
    fun sanitizeKeepsExistingEscapedQuoteBehaviour() {
        assertEquals("\"token\"=***", TransferFailureMessages.sanitize("\"token\": \"a\\\"b\""))
        assertEquals("password=*** tail", TransferFailureMessages.sanitize("password=\"a\\\"b c\" tail"))
    }

    @Test
    fun sanitizeCompletesQuicklyOnAdversarialBackslashes4096() {
        val result = TransferFailureMessages.sanitize("password=\"" + "\\".repeat(2047))
        assertTrue(result.length <= 4096)
        assertEquals("password=***", result)
    }

    @Test
    fun describeLongMessageKeepsErrnoTailForPermissionDenied() {
        val msg = "/" + "a".repeat(3000) + ": open failed: EACCES (Permission denied)"
        val result = TransferFailureMessages.describe(java.io.IOException(msg))
        assertTrue(result, result.startsWith("Izin akses ditolak"))
        assertTrue(result.length < 200)
    }

    @Test
    fun describeLongMessageKeepsErrnoTailForNoSpace() {
        val msg = "/" + "a".repeat(3000) + ": write failed: ENOSPC (No space left on device)"
        assertEquals("Ruang penyimpanan penuh", TransferFailureMessages.describe(java.io.IOException(msg)))
    }

    @Test
    fun describeFileNotFoundDoesNotLeakSlashInUrlPassword() {
        val msg = "ftp://u:pa/ss@host/file.txt: open failed: ENOENT (No such file or directory)"
        val result = TransferFailureMessages.describe(java.io.FileNotFoundException(msg))
        assertEquals("Berkas tidak ditemukan: file.txt", result)
        assertFalse(result.contains("ss@host"))
        assertFalse(result.contains("pa/ss"))
    }

    @Test
    fun sanitizeMasksPassphraseAndPasscodeWithoutOverMaskingBenignNames() {
        assertEquals("passphrase=***", TransferFailureMessages.sanitize("passphrase=abc"))

        val passcode = TransferFailureMessages.sanitize("passcode: 1234")
        assertTrue(passcode, passcode.contains("passcode"))
        assertTrue(passcode, passcode.contains("***"))
        assertFalse(passcode, passcode.contains("1234"))

        assertEquals(
            "my_passphrase=*** def",
            TransferFailureMessages.sanitize("my_passphrase=abc def")
        )

        assertEquals("passport.txt", TransferFailureMessages.sanitize("passport.txt"))
        assertEquals("compass.txt", TransferFailureMessages.sanitize("compass.txt"))
        assertEquals("pin kode.txt", TransferFailureMessages.sanitize("pin kode.txt"))
        assertEquals("passcodes.txt", TransferFailureMessages.sanitize("passcodes.txt"))
    }

    @Test
    fun describeCopyFailureSanitizesSourceNameWithSecretsAndControlOrBidiChars() {
        val secretResult = TransferFailureMessages.describeCopyFailure(
            IOException("x"),
            "passphrase=abc.txt"
        )
        assertTrue(secretResult, secretResult.contains("passphrase=***"))
        assertFalse(secretResult, secretResult.contains("abc.txt"))
        assertEquals("Gagal menyalin 'passphrase=***': x", secretResult)

        val bidiResult = TransferFailureMessages.describeCopyFailure(
            IOException("x"),
            "evil\u202Efdp.exe"
        )
        assertFalse(bidiResult, bidiResult.contains('\u202E'))
        assertEquals("Gagal menyalin 'evilfdp.exe': x", bidiResult)

        val controlResult = TransferFailureMessages.describeCopyFailure(
            IOException("x"),
            "berkas\nrahasia\t1.txt"
        )
        assertFalse(controlResult, controlResult.contains('\n'))
        assertFalse(controlResult, controlResult.contains('\t'))
        assertEquals("Gagal menyalin 'berkas rahasia 1.txt': x", controlResult)
    }

    private fun assertNoLoneSurrogates(text: String) {
        for (i in text.indices) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(
                    "High surrogate yatim pada indeks $i",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
                )
            } else if (Character.isLowSurrogate(ch)) {
                assertTrue(
                    "Low surrogate yatim pada indeks $i",
                    i > 0 && Character.isHighSurrogate(text[i - 1])
                )
            }
        }
    }
}
