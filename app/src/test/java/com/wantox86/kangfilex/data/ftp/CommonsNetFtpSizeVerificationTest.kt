package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException

class CommonsNetFtpSizeVerificationTest {

    private fun ftpFile(name: String, isDirectory: Boolean = false, size: Long = 100L): FTPFile {
        return FTPFile().apply {
            this.name = name
            this.type = if (isDirectory) FTPFile.DIRECTORY_TYPE else FTPFile.FILE_TYPE
            this.size = size
        }
    }

    private fun fakeClient(
        mlstSupported: Boolean = false,
        deletedPaths: MutableList<String> = mutableListOf(),
        onSize: (String?) -> Pair<Int, String> = { 500 to "500 SIZE not understood\r\n" },
        onMlistFile: (String?) -> Triple<FTPFile?, Int, String> = {
            Triple(null, 500, "500 MLST not understood\r\n")
        },
        onMlistDir: (String?) -> Triple<Array<FTPFile>, Int, String> = {
            Triple(emptyArray(), 500, "500 MLSD not understood\r\n")
        },
        onListFiles: (String?) -> Triple<Array<FTPFile>, Int, String> = {
            Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
        }
    ): FTPClient = object : FTPClient() {
        private var currentReplyCode: Int = 200
        private var currentReplyString: String = "200 OK\r\n"

        override fun isConnected(): Boolean = true

        override fun hasFeature(command: FTPCmd?): Boolean {
            return mlstSupported && command == FTPCmd.MLST
        }

        override fun sendCommand(command: String?, args: String?): Int {
            val (code, text) = if (command.equals("SIZE", ignoreCase = true)) {
                onSize(args)
            } else {
                200 to "200 OK\r\n"
            }
            currentReplyCode = code
            currentReplyString = text
            return code
        }

        override fun mlistFile(pathname: String?): FTPFile? {
            val (file, code, text) = onMlistFile(pathname)
            currentReplyCode = code
            currentReplyString = text
            return file
        }

        override fun mlistDir(pathname: String?): Array<FTPFile> {
            val (files, code, text) = onMlistDir(pathname)
            currentReplyCode = code
            currentReplyString = text
            return files
        }

        override fun listFiles(pathname: String?): Array<FTPFile> {
            val (files, code, text) = onListFiles(pathname)
            currentReplyCode = code
            currentReplyString = text
            return files
        }

        override fun completePendingCommand(): Boolean = true

        override fun deleteFile(pathname: String?): Boolean {
            if (pathname != null) {
                deletedPaths.add(pathname)
            }
            currentReplyCode = 250
            currentReplyString = "250 Deleted\r\n"
            return true
        }

        override fun getReplyCode(): Int = currentReplyCode

        override fun getReplyString(): String = currentReplyString
    }

    private fun uploadAndClose(
        connection: CommonsNetFtpConnection,
        payloadSize: Int,
        path: String = "/dir/file.bin"
    ) {
        val stream = FtpOutputStream(
            delegate = ByteArrayOutputStream(),
            connection = connection,
            ownsConnection = false,
            path = path
        )
        stream.write(ByteArray(payloadSize) { (it % 251).toByte() })
        stream.close()
    }

    @Test
    fun size213MatchingSucceedsWithoutDelete() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            deletedPaths = deletedPaths,
            onSize = { 213 to "213 10\r\n" }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat ukuran SIZE cocok", deletedPaths.isEmpty())
    }

    @Test
    fun size213MismatchThrowsIncompleteUploadAndDeletes() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            deletedPaths = deletedPaths,
            onSize = { 213 to "213 4\r\n" }
        )
        val conn = CommonsNetFtpConnection(client)

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat ukuran SIZE tidak cocok", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("Upload tidak lengkap: server menerima 4 dari 10 byte") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
    }

    @Test
    fun size550WithMlst250MatchingSucceedsWithoutDelete() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onMlistFile = {
                Triple(ftpFile("file.bin", size = 10L), 250, "250 End\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat MLST cocok", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithMlst550FallsBackToParentListingMatchingSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onMlistFile = {
                Triple(null, 550, "550 Permission denied\r\n")
            },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("file.bin", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(10L, conn.size("/dir/file.bin"))
        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat MLST 550 namun listing cocok", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithMlst550AndEmptyParentListingReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 File not found\r\n" },
            onMlistFile = {
                Triple(null, 550, "550 Permission denied\r\n")
            },
            onListFiles = {
                Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull("Listing kosong setelah MLST 550 harus mengembalikan null", conn.size("/dir/file.bin"))
        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat listing kosong", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithoutMlstFallsBackToParentListingMatchingSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("file.bin", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat listing induk cocok", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithMlst500FallsBackToParentListingMatchingSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onMlistFile = {
                Triple(null, 500, "500 MLST not understood\r\n")
            },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("file.bin", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat fallback listing induk cocok", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithoutMlstParentListingMissingFileThrowsUnverifiableWithoutDelete() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 File not found\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("other.bin", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        var sizeThrown: FileNotFoundException? = null
        try {
            conn.size("/dir/file.bin")
        } catch (e: FileNotFoundException) {
            sizeThrown = e
        }
        assertNotNull("size() harus melempar FileNotFoundException bila file non-dot tidak ada di listing non-kosong", sizeThrown)

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar UploadUnverifiedException saat file tidak ada di listing induk", thrown)
        assertTrue(
            "Exception harus bertipe UploadUnverifiedException, tetapi mendapat: ${thrown?.javaClass?.name}",
            thrown is UploadUnverifiedException
        )
        assertEquals(
            "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual.",
            thrown?.message
        )
        assertTrue("deleteFile tidak boleh dipanggil saat file tidak ditemukan di listing", deletedPaths.isEmpty())
    }

    @Test
    fun size550WithoutMlstParentListingFails425SkipsVerificationAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(emptyArray(), 425, "425 Failed to establish connection.\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat listing gagal dan verifikasi dilewati", deletedPaths.isEmpty())
    }

    @Test
    fun size500WithMlstMismatchThrowsIncompleteUploadAndDeletes() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 500 to "500 SIZE not understood\r\n" },
            onMlistFile = {
                Triple(ftpFile("file.bin", size = 3L), 250, "250 End\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat ukuran MLST tidak cocok", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("Upload tidak lengkap: server menerima 3 dari 10 byte") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
    }

    @Test
    fun size550WithoutMlstParentListingSizeMismatchThrowsIncompleteUploadAndDeletes() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("file.bin", size = 6L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat ukuran di listing induk tidak cocok", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("Upload tidak lengkap: server menerima 6 dari 10 byte") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
    }

    @Test
    fun size550WithoutMlstParentListingZeroSizeSucceedsWithoutDelete() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("file.bin", size = 0L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat ukuran di listing induk 0/tak terbukti", deletedPaths.isEmpty())
    }

    @Test
    fun dotfileMissingFromNonEmptyListingReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("visible.txt", size = 42L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull("Dotfile yang tidak muncul di listing harus mengembalikan null", conn.size("/dir/.hidden"))
        uploadAndClose(conn, payloadSize = 10, path = "/dir/.hidden")

        assertTrue("deleteFile tidak boleh dipanggil untuk dotfile yang tidak muncul di listing", deletedPaths.isEmpty())
    }

    @Test
    fun parentListingMatchesNfdServerNameAgainstNfcRequestedPath() {
        val deletedPaths = mutableListOf<String>()
        val nfdName = "cafe\u0301.txt"
        val nfcPath = "/dir/caf\u00E9.txt"
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile(nfdName, size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(10L, conn.size(nfcPath))
        uploadAndClose(conn, payloadSize = 10, path = nfcPath)

        assertTrue("deleteFile tidak boleh dipanggil saat nama NFD/NFC cocok", deletedPaths.isEmpty())
    }

    @Test
    fun parentListingMatchesNfcServerNameAgainstNfdRequestedPath() {
        val deletedPaths = mutableListOf<String>()
        val nfcName = "caf\u00E9.txt"
        val nfdPath = "/dir/cafe\u0301.txt"
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile(nfcName, size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(10L, conn.size(nfdPath))
        uploadAndClose(conn, payloadSize = 10, path = nfdPath)

        assertTrue("deleteFile tidak boleh dipanggil saat nama NFC/NFD cocok", deletedPaths.isEmpty())
    }

    @Test
    fun parentListingMatchesCaseInsensitiveName() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("FILE.BIN", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(10L, conn.size("/dir/file.bin"))
        uploadAndClose(conn, payloadSize = 10, path = "/dir/file.bin")

        assertTrue("deleteFile tidak boleh dipanggil saat pencocokan case-insensitive berhasil", deletedPaths.isEmpty())
    }

    @Test
    fun emptyParentListingReply226ReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull("Listing kosong (226) harus mengembalikan null", conn.size("/dir/file.bin"))
        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat listing kosong (226)", deletedPaths.isEmpty())
    }

    @Test
    fun emptyParentListingReply550NoFilesReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(emptyArray(), 550, "550 No files found\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull("Listing kosong (550 no files) harus mengembalikan null", conn.size("/dir/file.bin"))
        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat listing kosong (550 no files)", deletedPaths.isEmpty())
    }

    @Test
    fun zeroSizeInListingWithOtherNonZeroFileReturnsZeroAndDeletesOnNonEmptyUpload() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(
                        ftpFile("file.bin", size = 0L),
                        ftpFile("other.bin", size = 50L)
                    ),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(0L, conn.size("/dir/file.bin"))

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat ukuran 0 terbukti mismatch dengan bytesWritten > 0", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("Upload tidak lengkap: server menerima 0 dari 10 byte") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
    }

    @Test
    fun zeroSizeInListingWhenAllOtherFilesZeroOrDirectoryReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(
                        ftpFile("file.bin", size = 0L),
                        ftpFile("other.bin", size = 0L),
                        ftpFile("subdir", isDirectory = true, size = 4096L)
                    ),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull(
            "Ukuran 0 tanpa entri file lain berukuran > 0 harus mengembalikan null",
            conn.size("/dir/file.bin")
        )
        uploadAndClose(conn, payloadSize = 10)

        assertTrue("deleteFile tidak boleh dipanggil saat pelaporan ukuran tidak terbukti", deletedPaths.isEmpty())
    }

    @Test
    fun validZeroByteUploadWithListingZeroAndOtherNonZeroFileSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(
                        ftpFile("empty.bin", size = 0L),
                        ftpFile("other.bin", size = 50L)
                    ),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(0L, conn.size("/dir/empty.bin"))
        uploadAndClose(conn, payloadSize = 0, path = "/dir/empty.bin")

        assertTrue("deleteFile tidak boleh dipanggil saat upload sah 0 byte cocok dengan listing 0 byte", deletedPaths.isEmpty())
    }

    @Test
    fun nonAsciiMissingFromNonEmptyListingWithMojibakeReturnsNullAndSucceeds() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("laporan-\u00C3\u00A9.txt", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertNull(
            "Nama non-ASCII yang tidak cocok di listing (beda charset/mojibake) harus mengembalikan null",
            conn.size("/dir/laporan-\u00E9.txt")
        )
        uploadAndClose(conn, payloadSize = 10, path = "/dir/laporan-\u00E9.txt")

        assertTrue("deleteFile tidak boleh dipanggil untuk nama non-ASCII beda charset", deletedPaths.isEmpty())
    }

    @Test
    fun asciiMissingFromNonEmptyListingStillThrowsFileNotFound() {
        val client = fakeClient(
            mlstSupported = false,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("other.txt", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        var thrown: FileNotFoundException? = null
        try {
            conn.size("/dir/laporan-ascii.txt")
        } catch (e: FileNotFoundException) {
            thrown = e
        }

        assertNotNull("Nama ASCII yang tidak ada di listing non-kosong harus tetap melempar FileNotFoundException", thrown)
    }

    @Test
    fun nonAsciiMatchingViaNfcNfdStillReturnsSize() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = false,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 SIZE not allowed\r\n" },
            onListFiles = {
                Triple(
                    arrayOf(ftpFile("laporan-e\u0301.txt", size = 10L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val conn = CommonsNetFtpConnection(client)

        assertEquals(10L, conn.size("/dir/laporan-\u00E9.txt"))
        uploadAndClose(conn, payloadSize = 10, path = "/dir/laporan-\u00E9.txt")

        assertTrue("deleteFile tidak boleh dipanggil saat nama non-ASCII cocok via NFC/NFD", deletedPaths.isEmpty())
    }
}
