package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class CommonsNetFtpListReplyTest {

    private fun ftpFile(name: String, isDirectory: Boolean = false, size: Long = 100L): FTPFile {
        return FTPFile().apply {
            this.name = name
            this.type = if (isDirectory) FTPFile.DIRECTORY_TYPE else FTPFile.FILE_TYPE
            this.size = size
        }
    }

    private fun fakeClient(
        mlstSupported: Boolean = false,
        onListFiles: (String?) -> Triple<Array<FTPFile>, Int, String> = {
            Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
        },
        onMlistDir: (String?) -> Triple<Array<FTPFile>, Int, String> = {
            Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
        },
        onRetrieveFileStream: (String?) -> Pair<InputStream?, Int> = { null to 425 },
        onStoreFileStream: (String?) -> Pair<OutputStream?, Int> = { null to 425 }
    ): FTPClient = object : FTPClient() {
        private var currentReplyCode: Int = 200
        private var currentReplyString: String = "200 OK\r\n"

        override fun isConnected(): Boolean = true

        override fun hasFeature(command: FTPCmd?): Boolean {
            return mlstSupported && command == FTPCmd.MLST
        }

        override fun listFiles(pathname: String?): Array<FTPFile> {
            val (files, code, text) = onListFiles(pathname)
            currentReplyCode = code
            currentReplyString = text
            return files
        }

        override fun mlistDir(pathname: String?): Array<FTPFile> {
            val (files, code, text) = onMlistDir(pathname)
            currentReplyCode = code
            currentReplyString = text
            return files
        }

        override fun retrieveFileStream(remote: String?): InputStream? {
            val (stream, code) = onRetrieveFileStream(remote)
            currentReplyCode = code
            currentReplyString = "$code Reply\r\n"
            return stream
        }

        override fun storeFileStream(remote: String?): OutputStream? {
            val (stream, code) = onStoreFileStream(remote)
            currentReplyCode = code
            currentReplyString = "$code Reply\r\n"
            return stream
        }

        override fun getReplyCode(): Int = currentReplyCode

        override fun getReplyString(): String = currentReplyString
    }

    @Test
    fun listReply522ThrowsTlsErrorWithSessionReuseHint() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(
                    emptyArray(),
                    522,
                    "522 SSL connection failed: session reuse required\r\n"
                )
            }
        )
        val connection = CommonsNetFtpConnection(client)

        try {
            connection.list("/")
            fail("Seharusnya melempar VfsConnectionException untuk kode 522")
        } catch (e: VfsConnectionException) {
            assertEquals(ConnectionErrorKind.TLS_ERROR, e.kind)
            val msg = e.message.orEmpty()
            assertTrue("Pesan harus memuat 522: $msg", msg.contains("522"))
            assertTrue("Pesan harus memuat reuse sesi TLS: $msg", msg.contains("reuse sesi TLS"))
        }
    }

    @Test
    fun listReply550ThrowsFileNotFoundAndExistsReturnsFalse() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(emptyArray(), 550, "550 Failed to open directory.\r\n")
            }
        )
        val connection = CommonsNetFtpConnection(client)

        try {
            connection.list("/tidak-ada")
            fail("Seharusnya melempar FileNotFoundException untuk kode 550")
        } catch (_: FileNotFoundException) {
            // Diharapkan
        }

        assertFalse(connection.exists("/tidak-ada/file.txt"))
    }

    @Test
    fun listReply226EmptyArrayReturnsEmptyList() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(emptyArray(), 226, "226 Directory send OK.\r\n")
            }
        )
        val connection = CommonsNetFtpConnection(client)

        val entries = connection.list("/")
        assertTrue(entries.isEmpty())
    }

    @Test
    fun listReply226WithTwoFilesReturnsTwoEntries() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(
                    arrayOf(
                        ftpFile("dokumen.pdf", isDirectory = false, size = 2048L),
                        ftpFile("foto", isDirectory = true, size = 0L)
                    ),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val connection = CommonsNetFtpConnection(client)

        val entries = connection.list("/")
        assertEquals(2, entries.size)
        assertEquals("dokumen.pdf", entries[0].name)
        assertFalse(entries[0].isDirectory)
        assertEquals(2048L, entries[0].size)
        assertEquals("foto", entries[1].name)
        assertTrue(entries[1].isDirectory)
    }

    @Test
    fun mlsdReply500FallsBackToListFilesAndUses226Result() {
        var mlsdCalls = 0
        var listFilesCalls = 0
        val client = fakeClient(
            mlstSupported = true,
            onMlistDir = {
                mlsdCalls++
                Triple(emptyArray(), 500, "500 MLSD not understood.\r\n")
            },
            onListFiles = {
                listFilesCalls++
                Triple(
                    arrayOf(ftpFile("fallback.txt", size = 64L)),
                    226,
                    "226 Directory send OK.\r\n"
                )
            }
        )
        val connection = CommonsNetFtpConnection(client)

        val entries = connection.list("/pub")
        assertEquals(1, mlsdCalls)
        assertEquals(1, listFilesCalls)
        assertEquals(1, entries.size)
        assertEquals("fallback.txt", entries[0].name)
    }

    @Test
    fun mlsdReply522FailsWithTlsErrorWithoutFallback() {
        var mlsdCalls = 0
        var listFilesCalls = 0
        val client = fakeClient(
            mlstSupported = true,
            onMlistDir = {
                mlsdCalls++
                Triple(
                    emptyArray(),
                    522,
                    "522 SSL connection failed: session reuse required\r\n"
                )
            },
            onListFiles = {
                listFilesCalls++
                Triple(arrayOf(ftpFile("tidak-boleh-dipanggil.txt")), 226, "226 OK\r\n")
            }
        )
        val connection = CommonsNetFtpConnection(client)

        try {
            connection.list("/")
            fail("Seharusnya melempar VfsConnectionException untuk MLSD 522")
        } catch (e: VfsConnectionException) {
            assertEquals(ConnectionErrorKind.TLS_ERROR, e.kind)
            val msg = e.message.orEmpty()
            assertTrue("Pesan harus memuat 522: $msg", msg.contains("522"))
            assertTrue("Pesan harus memuat reuse sesi TLS: $msg", msg.contains("reuse sesi TLS"))
        }
        assertEquals(1, mlsdCalls)
        assertEquals(0, listFilesCalls)
    }

    @Test
    fun listReply450NoFilesFoundReturnsEmptyList() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(emptyArray(), 450, "450 No files found\r\n")
            }
        )
        val connection = CommonsNetFtpConnection(client)

        val entries = connection.list("/kosong")
        assertTrue(entries.isEmpty())
    }

    @Test
    fun listReply425ThrowsUnknownWithCodeInMessage() {
        val client = fakeClient(
            mlstSupported = false,
            onListFiles = {
                Triple(emptyArray(), 425, "425 Failed to establish connection.\r\n")
            }
        )
        val connection = CommonsNetFtpConnection(client)

        try {
            connection.list("/")
            fail("Seharusnya melempar VfsConnectionException untuk kode 425")
        } catch (e: VfsConnectionException) {
            assertEquals(ConnectionErrorKind.UNKNOWN, e.kind)
            val msg = e.message.orEmpty()
            assertTrue("Pesan harus memuat 425: $msg", msg.contains("425"))
        }
    }

    @Test
    fun retrieveAndStoreStreamReply522IncludeSessionReuseHint() {
        val client = fakeClient(
            mlstSupported = false,
            onRetrieveFileStream = { null to 522 },
            onStoreFileStream = { null to 522 }
        )
        val connection = CommonsNetFtpConnection(client)

        try {
            connection.retrieveStream("/berkas.bin")
            fail("Seharusnya melempar IOException untuk retrieveStream 522")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertTrue("Pesan harus memuat 522: $msg", msg.contains("522"))
            assertTrue("Pesan harus memuat reuse sesi TLS: $msg", msg.contains("reuse sesi TLS"))
        }

        try {
            connection.storeStream("/berkas.bin", overwrite = true)
            fail("Seharusnya melempar IOException untuk storeStream 522")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertTrue("Pesan harus memuat 522: $msg", msg.contains("522"))
            assertTrue("Pesan harus memuat reuse sesi TLS: $msg", msg.contains("reuse sesi TLS"))
        }
    }
}
