package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.atomic.AtomicBoolean

class SmbVfsProviderTest {

    private fun testConfig(
        id: String = "srv-smb-1",
        host: String = "192.168.1.50",
        shareName: String? = "Media"
    ): ServerConfig = ServerConfig(
        id = id,
        label = "NAS Rumah",
        protocol = ProtocolType.SMB,
        host = host,
        port = 445,
        rootPath = "/",
        username = "tester",
        authType = AuthType.PASSWORD,
        shareName = shareName
    )

    @Test
    fun connectSuccessAndSecondConnectClosesPreviousSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstSession = FakeSmbShareSession()
        val secondSession = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(firstSession, secondSession))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertFalse(provider.isConnected())
        assertTrue(provider.connect().isSuccess)
        assertTrue(provider.isConnected())
        assertEquals(1, connector.connectCount)
        assertFalse(firstSession.closed)

        assertTrue(provider.connect().isSuccess)
        assertEquals(2, connector.connectCount)
        assertTrue(firstSession.closed)
        assertFalse(secondSession.closed)
        assertTrue(provider.isConnected())
    }

    @Test
    fun connectFailsWithConfigInvalidWhenShareNameBlank() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connector = FakeConnector()
        val provider = SmbVfsProvider(
            config = testConfig(shareName = "   "),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, error?.kind)
        assertEquals(0, connector.connectCount)
    }

    @Test
    fun connectFailsWithConfigInvalidWhenHostBlank() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connector = FakeConnector()
        val provider = SmbVfsProvider(
            config = testConfig(host = ""),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, error?.kind)
        assertEquals(0, connector.connectCount)
    }

    @Test
    fun connectWrapsNonVfsExceptionAsUnknownWithoutLeakingSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dummySecret = "pw-uji-rahasia"
        val connector = FakeConnector(
            errorFactory = { RuntimeException("error internal $dummySecret") }
        )
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = dummySecret,
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.UNKNOWN, error?.kind)
        assertFalse(error?.message.orEmpty().contains(dummySecret))
        assertFalse(error?.cause?.message.orEmpty().contains(dummySecret))
        assertFalse(provider.toString().contains(dummySecret))
    }

    @Test
    fun connectPropagatesVfsConnectionExceptionAsIs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connector = FakeConnector(
            errorFactory = { VfsConnectionException(ConnectionErrorKind.AUTH_FAILED) }
        )
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.AUTH_FAILED, error?.kind)
    }

    @Test
    fun listFilesConvertsEntriesWithLeadingSlashUnicodeSpacesAndRootRelativeEmpty() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession().apply {
            directories.add("docs")
            files["Foto Liburan é 日本.txt"] = "halo".toByteArray()
            files["docs/catatan penting.md"] = "isi".toByteArray()
        }
        val connector = FakeConnector(mutableListOf(session))
        val config = testConfig(id = "smb-nas-42")
        val provider = SmbVfsProvider(
            config = config,
            secret = null,
            connector = connector,
            ioDispatcher = dispatcher
        )

        val rootResult = provider.listFiles("/")
        assertTrue(rootResult.isSuccess)
        assertEquals(listOf(""), session.listedPaths)

        val rootItems = rootResult.getOrThrow().associateBy { it.name }
        assertEquals(setOf("docs", "Foto Liburan é 日本.txt"), rootItems.keys)

        val unicodeFile = rootItems.getValue("Foto Liburan é 日本.txt")
        assertEquals("/Foto Liburan é 日本.txt", unicodeFile.path)
        assertFalse(unicodeFile.isDirectory)
        assertEquals("halo".toByteArray().size.toLong(), unicodeFile.size)
        assertEquals("smb-nas-42", unicodeFile.providerId)
        assertFalse(unicodeFile.isSymlink)
        assertNull(unicodeFile.childDirCount)
        assertNull(unicodeFile.childFileCount)

        val docsDir = rootItems.getValue("docs")
        assertEquals("/docs", docsDir.path)
        assertTrue(docsDir.isDirectory)

        val subResult = provider.listFiles("//docs/")
        assertTrue(subResult.isSuccess)
        val subItems = subResult.getOrThrow()
        assertEquals(1, subItems.size)
        assertEquals("/docs/catatan penting.md", subItems.single().path)
    }

    @Test
    fun readWriteRoundtripOverwriteGuardAndHandleClosing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val payload1 = byteArrayOf(0, 1, 2, 127, -128, 42)
        provider.openOutputStream("/data.bin", overwrite = false).use { out ->
            assertEquals(1, session.openHandleCount)
            out.write(payload1)
        }
        assertEquals(0, session.openHandleCount)

        val read1 = provider.openInputStream("/data.bin").use { input ->
            assertEquals(1, session.openHandleCount)
            input.readBytes()
        }
        assertEquals(0, session.openHandleCount)
        assertArrayEquals(payload1, read1)

        var threwAlreadyExists = false
        try {
            provider.openOutputStream("/data.bin", overwrite = false).close()
        } catch (_: FileAlreadyExistsException) {
            threwAlreadyExists = true
        }
        assertTrue(threwAlreadyExists)
        assertEquals(0, session.openHandleCount)

        val payload2 = "versi-baru".toByteArray()
        provider.openOutputStream("/data.bin", overwrite = true).use { out ->
            out.write(payload2)
        }
        assertEquals(0, session.openHandleCount)
        assertArrayEquals(payload2, provider.openInputStream("/data.bin").use { it.readBytes() })

        // Handle tetap tertutup saat exception terjadi di tengah baca
        session.failOnReadMidStream = true
        var readFailed = false
        try {
            provider.openInputStream("/data.bin").use { input ->
                assertEquals(1, session.openHandleCount)
                input.readBytes()
            }
        } catch (_: IOException) {
            readFailed = true
        }
        assertTrue(readFailed)
        assertEquals(0, session.openHandleCount)
    }

    @Test
    fun mkdirDeleteRenameAndExistsBehavior() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.exists("/"))
        assertFalse(provider.exists("/folderA"))

        assertTrue(provider.createDirectory("/folderA").isSuccess)
        assertTrue(provider.exists("/folderA"))
        // Sudah ada -> failure
        assertTrue(provider.createDirectory("/folderA").isFailure)

        provider.openOutputStream("/folderA/file.txt", overwrite = false).use {
            it.write("abc".toByteArray())
        }
        assertTrue(provider.exists("/folderA/file.txt"))

        assertTrue(provider.rename("/folderA/file.txt", "/folderA/renamed.txt").isSuccess)
        assertFalse(provider.exists("/folderA/file.txt"))
        assertTrue(provider.exists("/folderA/renamed.txt"))

        // Hapus root "/" ditolak
        assertTrue(provider.delete("/", recursive = true).isFailure)

        // Hapus non-rekursif pada folder tidak kosong -> gagal
        assertTrue(provider.delete("/folderA", recursive = false).isFailure)
        assertTrue(provider.exists("/folderA"))

        // Hapus rekursif -> sukses
        assertTrue(provider.delete("/folderA", recursive = true).isSuccess)
        assertFalse(provider.exists("/folderA"))
        assertFalse(provider.exists("/folderA/renamed.txt"))
    }

    @Test
    fun autoReconnectWhenSessionMarkedDisconnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session1 = FakeSmbShareSession()
        val session2 = FakeSmbShareSession().apply {
            files["setelah-reconnect.txt"] = "ok".toByteArray()
        }
        val connector = FakeConnector(mutableListOf(session1, session2))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.connectCount)

        session1.isConnected = false
        assertFalse(provider.isConnected())

        val listResult = provider.listFiles("/")
        assertTrue(listResult.isSuccess)
        assertEquals(2, connector.connectCount)
        assertTrue(session1.closed)
        assertTrue(provider.isConnected())
        assertEquals(listOf("setelah-reconnect.txt"), listResult.getOrThrow().map { it.name })
    }

    @Test
    fun autoReconnectOnceOnSocketExceptionDuringOperation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session1 = FakeSmbShareSession().apply {
            failNextOperation = { SocketException("Connection reset") }
        }
        val session2 = FakeSmbShareSession().apply {
            files["pulih.txt"] = "ok".toByteArray()
        }
        val connector = FakeConnector(mutableListOf(session1, session2))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.connectCount)

        val result = provider.listFiles("/")
        assertTrue(result.isSuccess)
        assertEquals(2, connector.connectCount)
        assertEquals(listOf("pulih.txt"), result.getOrThrow().map { it.name })
    }

    @Test
    fun autoReconnectFailureReturnsFailureWithoutInfiniteLoop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session1 = FakeSmbShareSession().apply {
            failNextOperation = { SocketException("Broken pipe") }
        }
        val connector = FakeConnector(
            sessions = mutableListOf(session1),
            errorFactory = { VfsConnectionException(ConnectionErrorKind.UNREACHABLE) }
        )
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.connectCount)

        val result = provider.listFiles("/")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.UNREACHABLE, error?.kind)
        // Hanya 1x connect awal + 1x upaya reconnect
        assertEquals(2, connector.connectCount)
    }

    @Test
    fun rejectsParentTraversalPathsAndDisconnectClosesSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertTrue(provider.isConnected())

        val listBad = provider.listFiles("/docs/../rahasia")
        assertTrue(listBad.isFailure)
        assertTrue(listBad.exceptionOrNull() is IllegalArgumentException)

        assertTrue(provider.createDirectory("/../baru").isFailure)
        assertTrue(provider.delete("/a/..", recursive = false).isFailure)
        assertTrue(provider.rename("/a.txt", "/../b.txt").isFailure)

        var inputRejected = false
        try {
            provider.openInputStream("/../a.txt")
        } catch (_: IllegalArgumentException) {
            inputRejected = true
        }
        assertTrue(inputRejected)

        var outputRejected = false
        try {
            provider.openOutputStream("/a/../b.txt", overwrite = true)
        } catch (_: IllegalArgumentException) {
            outputRejected = true
        }
        assertTrue(outputRejected)

        provider.disconnect()
        assertTrue(session.closed)
        assertFalse(provider.isConnected())
    }

    @Test
    fun normalizesPathsAndRejectsBackslashAndSlashParentTraversal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession().apply {
            directories.add("a")
            directories.add("a/b")
            files["file..txt"] = "isi".toByteArray()
            files["..abc"] = "awal".toByteArray()
            files["a/item.txt"] = "satu".toByteArray()
            files["a/b/dalam.txt"] = "dua".toByteArray()
        }
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val invalidPaths = listOf("..\\x", "x\\..", "a\\..\\b", "a/../b", "/a/..", "..")
        for (badPath in invalidPaths) {
            val result = provider.listFiles(badPath)
            assertTrue("Path seharusnya ditolak: $badPath", result.isFailure)
            assertTrue(
                "Error seharusnya IllegalArgumentException untuk: $badPath",
                result.exceptionOrNull() is IllegalArgumentException
            )
        }
        assertEquals(0, connector.connectCount)
        assertTrue(session.listedPaths.isEmpty())

        // Path dengan ".." sebagai bagian nama tetap valid
        assertTrue(provider.exists("file..txt"))
        assertTrue(provider.exists("..abc"))
        assertArrayEquals("isi".toByteArray(), provider.openInputStream("file..txt").use { it.readBytes() })

        // Segmen "." dibuang dan pemisah "\" dinormalisasi menjadi path relatif SMB dengan "/"
        val dotA = provider.listFiles("./a")
        assertTrue(dotA.isSuccess)
        assertEquals(listOf("a"), session.listedPaths)
        assertTrue(dotA.getOrThrow().any { it.name == "item.txt" })

        val backslashPath = provider.listFiles("a\\b")
        assertTrue(backslashPath.isSuccess)
        assertEquals(listOf("a", "a/b"), session.listedPaths)
        assertEquals(listOf("dalam.txt"), backslashPath.getOrThrow().map { it.name })
    }

    @Test
    fun listFilesAfterDisconnectFailsWithoutReconnecting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val connectCountBefore = connector.connectCount

        val result = provider.listFiles("/")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Provider sudah ditutup", error?.message)
        assertEquals(connectCountBefore, connector.connectCount)
    }

    @Test
    fun openInputStreamAfterDisconnectThrowsWithoutReconnecting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession().apply {
            files["data.txt"] = "isi".toByteArray()
        }
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val connectCountBefore = connector.connectCount

        var inputError: IOException? = null
        try {
            provider.openInputStream("/data.txt")
        } catch (e: IOException) {
            inputError = e
        }
        assertEquals("Provider sudah ditutup", inputError?.message)
        assertEquals(connectCountBefore, connector.connectCount)
    }

    @Test
    fun connectAfterDisconnectReturnsFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeSmbShareSession()
        val connector = FakeConnector(mutableListOf(session))
        val provider = SmbVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val connectCountBefore = connector.connectCount

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Provider sudah ditutup", error?.message)
        assertEquals(connectCountBefore, connector.connectCount)
    }

    private class FakeConnector(
        private val sessions: MutableList<FakeSmbShareSession> = mutableListOf(),
        private val errorFactory: (() -> Throwable)? = null
    ) : SmbSessionConnector {
        var connectCount: Int = 0
            private set

        override fun connect(config: ServerConfig, secret: String?): SmbShareSession {
            connectCount++
            if (sessions.isNotEmpty()) {
                return sessions.removeAt(0)
            }
            errorFactory?.let { throw it() }
            return FakeSmbShareSession()
        }
    }

    private class FakeSmbShareSession : SmbShareSession {
        val directories = linkedSetOf("")
        val files = linkedMapOf<String, ByteArray>()
        val listedPaths = mutableListOf<String>()

        override var isConnected: Boolean = true
        var closed: Boolean = false
            private set
        var openHandleCount: Int = 0
            private set

        var failNextOperation: (() -> Throwable)? = null
        var failOnReadMidStream: Boolean = false

        private fun checkFault() {
            val fault = failNextOperation
            if (fault != null) {
                failNextOperation = null
                throw fault()
            }
        }

        override fun list(path: String): List<SmbEntry> {
            listedPaths.add(path)
            checkFault()
            if (path !in directories) {
                throw FileNotFoundException("Folder tidak ditemukan: $path")
            }
            val prefix = if (path.isEmpty()) "" else "$path/"
            val result = mutableListOf<SmbEntry>()

            for (dir in directories) {
                if (dir.isEmpty() || dir == path) continue
                if (dir.startsWith(prefix)) {
                    val remainder = dir.removePrefix(prefix)
                    if (!remainder.contains('/')) {
                        result.add(
                            SmbEntry(
                                name = remainder,
                                isDirectory = true,
                                size = 0L,
                                lastModified = 1_700_000_000_000L
                            )
                        )
                    }
                }
            }
            for ((filePath, bytes) in files) {
                if (filePath.startsWith(prefix)) {
                    val remainder = filePath.removePrefix(prefix)
                    if (!remainder.contains('/')) {
                        result.add(
                            SmbEntry(
                                name = remainder,
                                isDirectory = false,
                                size = bytes.size.toLong(),
                                lastModified = 1_700_000_000_000L
                            )
                        )
                    }
                }
            }
            return result
        }

        override fun openRead(path: String): InputStream {
            checkFault()
            val data = files[path] ?: throw FileNotFoundException("File tidak ditemukan: $path")
            openHandleCount++
            val delegate = ByteArrayInputStream(data)
            val closedFlag = AtomicBoolean(false)
            return object : InputStream() {
                override fun read(): Int {
                    if (failOnReadMidStream) throw IOException("Baca gagal di tengah stream")
                    return delegate.read()
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (failOnReadMidStream) throw IOException("Baca gagal di tengah stream")
                    return delegate.read(b, off, len)
                }

                override fun close() {
                    if (closedFlag.compareAndSet(false, true)) {
                        openHandleCount--
                        delegate.close()
                    }
                }
            }
        }

        override fun openWrite(path: String, overwrite: Boolean): OutputStream {
            checkFault()
            if (!overwrite && (path in files || path in directories)) {
                throw FileAlreadyExistsException(path)
            }
            if (path in directories) {
                throw IOException("Target adalah folder: $path")
            }
            openHandleCount++
            val buffer = ByteArrayOutputStream()
            val closedFlag = AtomicBoolean(false)
            return object : OutputStream() {
                override fun write(b: Int) {
                    buffer.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    buffer.write(b, off, len)
                }

                override fun close() {
                    if (closedFlag.compareAndSet(false, true)) {
                        try {
                            files[path] = buffer.toByteArray()
                        } finally {
                            openHandleCount--
                        }
                    }
                }
            }
        }

        override fun mkdir(path: String) {
            checkFault()
            if (path in directories || path in files) {
                throw FileAlreadyExistsException(path)
            }
            directories.add(path)
        }

        override fun delete(path: String, recursive: Boolean) {
            checkFault()
            if (path in files) {
                files.remove(path)
                return
            }
            if (path in directories) {
                val prefix = "$path/"
                val childDirs = directories.filter { it.startsWith(prefix) }
                val childFiles = files.keys.filter { it.startsWith(prefix) }
                if (!recursive && (childDirs.isNotEmpty() || childFiles.isNotEmpty())) {
                    throw IOException("Folder tidak kosong: $path")
                }
                childDirs.forEach { directories.remove(it) }
                childFiles.forEach { files.remove(it) }
                directories.remove(path)
                return
            }
            throw FileNotFoundException("Tidak ditemukan: $path")
        }

        override fun rename(oldPath: String, newPath: String) {
            checkFault()
            if (newPath in files || newPath in directories) {
                throw FileAlreadyExistsException(newPath)
            }
            if (oldPath in files) {
                val content = files.remove(oldPath)!!
                files[newPath] = content
                return
            }
            if (oldPath in directories) {
                val prefix = "$oldPath/"
                val movedDirs = directories.filter { it == oldPath || it.startsWith(prefix) }
                val movedFiles = files.entries.filter { it.key.startsWith(prefix) }
                    .map { it.key to it.value }
                movedDirs.forEach { directories.remove(it) }
                movedFiles.forEach { files.remove(it.first) }
                movedDirs.forEach { dir ->
                    val updated = if (dir == oldPath) newPath else "$newPath/${dir.removePrefix(prefix)}"
                    directories.add(updated)
                }
                movedFiles.forEach { (k, v) ->
                    files["$newPath/${k.removePrefix(prefix)}"] = v
                }
                return
            }
            throw FileNotFoundException("Sumber tidak ditemukan: $oldPath")
        }

        override fun exists(path: String): Boolean {
            checkFault()
            return path.isEmpty() || path in files || path in directories
        }

        override fun isDirectory(path: String): Boolean {
            checkFault()
            return path.isEmpty() || path in directories
        }

        override fun close() {
            closed = true
            isConnected = false
        }
    }
}
