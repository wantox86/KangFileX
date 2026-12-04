package com.wantox86.kangfilex.data.ftp

import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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
    fun size550WithMlst550ThrowsFileMissingAndDeletes() {
        val deletedPaths = mutableListOf<String>()
        val client = fakeClient(
            mlstSupported = true,
            deletedPaths = deletedPaths,
            onSize = { 550 to "550 File not found\r\n" },
            onMlistFile = {
                Triple(null, 550, "550 File not found\r\n")
            }
        )
        val conn = CommonsNetFtpConnection(client)

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat MLST membalas 550", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("file tidak ditemukan di server setelah diunggah") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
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
    fun size550WithoutMlstParentListingMissingFileThrowsFileMissingAndDeletes() {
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

        var thrown: IOException? = null
        try {
            uploadAndClose(conn, payloadSize = 10)
        } catch (e: IOException) {
            thrown = e
        }

        assertNotNull("Harus melempar IOException saat file tidak ada di listing induk", thrown)
        assertTrue(
            "Pesan error tidak sesuai: ${thrown?.message}",
            thrown?.message?.contains("file tidak ditemukan di server setelah diunggah") == true
        )
        assertEquals(listOf("/dir/file.bin"), deletedPaths)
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
}
