package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicInteger

class FtpVfsProviderTest {

    private fun testConfig(
        id: String = "srv-ftp-1",
        host: String = "192.168.1.20",
        protocol: ProtocolType = ProtocolType.FTPES
    ): ServerConfig = ServerConfig(
        id = id,
        label = "FTP Kantor",
        protocol = protocol,
        host = host,
        port = protocol.defaultPort,
        rootPath = "/",
        username = "tester",
        authType = AuthType.PASSWORD,
        passiveMode = true
    )

    @Test
    fun connectSuccessAndSecondConnectClosesPreviousControl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val conn1 = FakeFtpConnection(state)
        val conn2 = FakeFtpConnection(state)
        val connector = FakeFtpConnector(state, queued = mutableListOf(conn1, conn2))
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertFalse(provider.isConnected())
        assertTrue(provider.connect().isSuccess)
        assertTrue(provider.isConnected())
        assertEquals(1, connector.openCount)
        assertFalse(conn1.closed)

        assertTrue(provider.connect().isSuccess)
        assertEquals(2, connector.openCount)
        assertTrue(conn1.closed)
        assertFalse(conn2.closed)
        assertTrue(provider.isConnected())
    }

    @Test
    fun connectFailsWithConfigInvalidWhenHostBlank() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(host = "   "),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, error?.kind)
        assertEquals(0, connector.openCount)
    }

    @Test
    fun connectWrapsNonVfsExceptionAsUnknownWithoutLeakingSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dummySecret = "pw-uji-rahasia"
        val state = FakeFtpServerState()
        val connector = FakeFtpConnector(
            state = state,
            errorFactory = { RuntimeException("gagal autentikasi dengan $dummySecret") }
        )
        val provider = FtpVfsProvider(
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
    fun listFilesMapsSpacesUnicodeAndSymlink() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            directories.add("/docs")
            files["/Dokumen é 日本 .txt"] = "halo dunia".toByteArray()
            symlinks["/tautan-dir"] = true
        }
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(id = "ftp-server-9"),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val result = provider.listFiles("/")
        assertTrue(result.isSuccess)
        val byName = result.getOrThrow().associateBy { it.name }
        assertEquals(setOf("docs", "Dokumen é 日本 .txt", "tautan-dir"), byName.keys)

        val unicodeFile = byName.getValue("Dokumen é 日本 .txt")
        assertEquals("/Dokumen é 日本 .txt", unicodeFile.path)
        assertFalse(unicodeFile.isDirectory)
        assertFalse(unicodeFile.isSymlink)
        assertEquals("halo dunia".toByteArray().size.toLong(), unicodeFile.size)
        assertEquals("ftp-server-9", unicodeFile.providerId)
        assertNull(unicodeFile.childDirCount)
        assertNull(unicodeFile.childFileCount)

        val symlink = byName.getValue("tautan-dir")
        assertEquals("/tautan-dir", symlink.path)
        assertTrue(symlink.isSymlink)
    }

    @Test
    fun readWriteRoundtripUsesDedicatedConnectionsAndClosesThem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        val payload = byteArrayOf(1, 2, 3, 127, -128, 99)
        provider.openOutputStream("/upload.bin", overwrite = false).use { out ->
            assertEquals(1, state.activeConnections.get())
            out.write(payload)
        }
        assertEquals(0, state.activeConnections.get())

        val readBack = provider.openInputStream("/upload.bin").use { input ->
            assertEquals(1, state.activeConnections.get())
            input.readBytes()
        }
        assertEquals(0, state.activeConnections.get())
        assertArrayEquals(payload, readBack)

        // overwrite = false pada file yang sudah ada -> FileAlreadyExistsException & koneksi ditutup
        var threwAlreadyExists = false
        try {
            provider.openOutputStream("/upload.bin", overwrite = false).close()
        } catch (_: FileAlreadyExistsException) {
            threwAlreadyExists = true
        }
        assertTrue(threwAlreadyExists)
        assertEquals(0, state.activeConnections.get())

        val updated = "versi-2".toByteArray()
        provider.openOutputStream("/upload.bin", overwrite = true).use { out ->
            out.write(updated)
        }
        assertEquals(0, state.activeConnections.get())
        assertArrayEquals(updated, provider.openInputStream("/upload.bin").use { it.readBytes() })
        assertEquals(0, state.activeConnections.get())
    }

    @Test
    fun copyWithinSameProviderAndListConcurrentlyDoesNotDeadlock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val originalBytes = "isi file sumber untuk salin FTP ke FTP".toByteArray()
        val state = FakeFtpServerState().apply {
            files["/sumber.txt"] = originalBytes
        }
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        withTimeout(5_000L) {
            provider.openInputStream("/sumber.txt").use { input ->
                provider.openOutputStream("/salinan.txt", overwrite = false).use { output ->
                    // Listing saat kedua stream data terbuka tidak boleh deadlock
                    val listed = provider.listFiles("/")
                    assertTrue(listed.isSuccess)
                    assertTrue(listed.getOrThrow().any { it.name == "sumber.txt" })

                    val buf = ByteArray(16)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                    }
                }
            }
        }

        assertArrayEquals(originalBytes, state.files["/salinan.txt"])
        provider.disconnect()
        assertEquals(0, state.activeConnections.get())
    }

    @Test
    fun mkdirDeleteRecursiveWithoutTraversingSymlinkRenameAndExists() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            directories.add("/target-aman")
            files["/target-aman/penting.txt"] = "jangan-hapus".toByteArray()
        }
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.exists("/"))
        assertFalse(provider.exists("/kerja"))

        assertTrue(provider.createDirectory("/kerja").isSuccess)
        assertTrue(provider.exists("/kerja"))
        assertTrue(provider.createDirectory("/kerja").isFailure)

        assertTrue(provider.createDirectory("/kerja/sub").isSuccess)
        provider.openOutputStream("/kerja/sub/data.txt", overwrite = false).use {
            it.write("abc".toByteArray())
        }
        // Symlink anak yang dilaporkan sebagai directory symlink
        state.symlinks["/kerja/link-ke-target"] = true

        assertTrue(provider.rename("/kerja/sub/data.txt", "/kerja/sub/baru.txt").isSuccess)
        assertFalse(provider.exists("/kerja/sub/data.txt"))
        assertTrue(provider.exists("/kerja/sub/baru.txt"))

        // Hapus root ditolak
        assertTrue(provider.delete("/", recursive = true).isFailure)

        // Non-rekursif pada folder tidak kosong gagal
        assertTrue(provider.delete("/kerja", recursive = false).isFailure)
        assertTrue(provider.exists("/kerja"))

        // Rekursif menghapus isi folder & symlink sebagai file tanpa menelusuri symlink
        assertTrue(provider.delete("/kerja", recursive = true).isSuccess)
        assertFalse(provider.exists("/kerja"))
        assertFalse("/kerja/link-ke-target" in state.symlinks)
        assertFalse(state.listedPaths.contains("/kerja/link-ke-target"))
        // Folder target aman tetap utuh
        assertTrue(provider.exists("/target-aman/penting.txt"))
    }

    @Test
    fun recursiveDeleteTooDeepFailsBeforeDeletingAnything() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        var path = ""
        repeat(com.wantox86.kangfilex.domain.vfs.RecursionLimits.MAX_DEPTH + 3) { path += "/d"; state.directories.add(path) }
        state.files["/d/keep.txt"] = "x".toByteArray()
        val provider = FtpVfsProvider(testConfig(), "pw-uji", FakeFtpConnector(state), ioDispatcher = dispatcher)

        val r = provider.delete("/d", recursive = true)

        assertTrue(r.exceptionOrNull() is com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException)
        assertTrue("tak ada state parsial", "/d/keep.txt" in state.files && "/d" in state.directories)
    }

    @Test
    fun autoReconnectWhenControlNotAlive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            files["/pulih.txt"] = "ok".toByteArray()
        }
        val conn1 = FakeFtpConnection(state)
        val conn2 = FakeFtpConnection(state)
        val connector = FakeFtpConnector(state, queued = mutableListOf(conn1, conn2))
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.openCount)

        conn1.alive = false
        assertFalse(provider.isConnected())

        val result = provider.listFiles("/")
        assertTrue(result.isSuccess)
        assertEquals(2, connector.openCount)
        assertTrue(conn1.closed)
        assertTrue(provider.isConnected())
        assertEquals(listOf("pulih.txt"), result.getOrThrow().map { it.name })
    }

    @Test
    fun autoReconnectOnceOnSocketExceptionDuringOperation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            files["/setelah-reset.txt"] = "ok".toByteArray()
        }
        val conn1 = FakeFtpConnection(state).apply {
            failNextOperation = { SocketException("Connection reset") }
        }
        val conn2 = FakeFtpConnection(state)
        val connector = FakeFtpConnector(state, queued = mutableListOf(conn1, conn2))
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.openCount)

        val result = provider.listFiles("/")
        assertTrue(result.isSuccess)
        assertEquals(2, connector.openCount)
        assertTrue(conn1.closed)
        assertEquals(listOf("setelah-reset.txt"), result.getOrThrow().map { it.name })
    }

    @Test
    fun autoReconnectFailureReturnsFailureWithBoundedOpenCount() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val conn1 = FakeFtpConnection(state).apply {
            failNextOperation = { SocketException("Broken pipe") }
        }
        val connector = FakeFtpConnector(
            state = state,
            queued = mutableListOf(conn1),
            errorFactory = { VfsConnectionException(ConnectionErrorKind.UNREACHABLE) }
        )
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertEquals(1, connector.openCount)

        val result = provider.listFiles("/")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? VfsConnectionException
        assertEquals(ConnectionErrorKind.UNREACHABLE, error?.kind)
        // 1 connect awal + 1 upaya reconnect
        assertEquals(2, connector.openCount)
    }

    @Test
    fun rejectsParentTraversalAndDisconnectClosesControl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val conn = FakeFtpConnection(state)
        val connector = FakeFtpConnector(state, queued = mutableListOf(conn))
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        assertTrue(provider.isConnected())

        val badList = provider.listFiles("/docs/../rahasia")
        assertTrue(badList.isFailure)
        assertTrue(badList.exceptionOrNull() is IllegalArgumentException)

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
        assertTrue(conn.closed)
        assertFalse(provider.isConnected())
    }

    @Test
    fun normalizesPathsAndRejectsBackslashAndSlashParentTraversal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            directories.add("/a")
            directories.add("/a/b")
            files["/file..txt"] = "isi".toByteArray()
            files["/..abc"] = "awal".toByteArray()
            files["/a/item.txt"] = "satu".toByteArray()
            files["/a/b/dalam.txt"] = "dua".toByteArray()
        }
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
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
        assertEquals(0, connector.openCount)
        assertTrue(state.listedPaths.isEmpty())

        // Path dengan ".." sebagai bagian nama tetap valid
        assertTrue(provider.exists("file..txt"))
        assertTrue(provider.exists("..abc"))
        assertArrayEquals("isi".toByteArray(), provider.openInputStream("file..txt").use { it.readBytes() })

        // Segmen "." dibuang dan pemisah "\" dinormalisasi menjadi "/"
        val dotA = provider.listFiles("./a")
        assertTrue(dotA.isSuccess)
        assertEquals(listOf("/a"), state.listedPaths)
        assertTrue(dotA.getOrThrow().any { it.name == "item.txt" })

        val backslashPath = provider.listFiles("a\\b")
        assertTrue(backslashPath.isSuccess)
        assertEquals(listOf("/a", "/a/b"), state.listedPaths)
        assertEquals(listOf("dalam.txt"), backslashPath.getOrThrow().map { it.name })
    }

    @Test
    fun listFilesAfterDisconnectFailsWithoutReconnecting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val openCountBefore = connector.openCount

        val result = provider.listFiles("/")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Provider sudah ditutup", error?.message)
        assertEquals(openCountBefore, connector.openCount)
    }

    @Test
    fun openStreamsAfterDisconnectThrowWithoutReconnecting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState().apply {
            files["/data.txt"] = "isi".toByteArray()
        }
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val openCountBefore = connector.openCount

        var inputError: IOException? = null
        try {
            provider.openInputStream("/data.txt")
        } catch (e: IOException) {
            inputError = e
        }
        assertEquals("Provider sudah ditutup", inputError?.message)

        var outputError: IOException? = null
        try {
            provider.openOutputStream("/baru.txt", overwrite = true)
        } catch (e: IOException) {
            outputError = e
        }
        assertEquals("Provider sudah ditutup", outputError?.message)
        assertEquals(openCountBefore, connector.openCount)
    }

    @Test
    fun disconnectClosesActiveDedicatedConnections() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val controlConn = FakeFtpConnection(state)
        val dedicatedConn = FakeFtpConnection(state)
        val connector = FakeFtpConnector(state, queued = mutableListOf(controlConn, dedicatedConn))
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        val out = provider.openOutputStream("/sedang-upload.bin", overwrite = true)
        assertFalse(dedicatedConn.closed)
        assertEquals(2, state.activeConnections.get())

        provider.disconnect()

        assertTrue(controlConn.closed)
        assertTrue(dedicatedConn.closed)
        assertEquals(0, state.activeConnections.get())
        runCatching { out.close() }
    }

    @Test
    fun connectAfterDisconnectReturnsFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = FakeFtpServerState()
        val connector = FakeFtpConnector(state)
        val provider = FtpVfsProvider(
            config = testConfig(),
            secret = "pw-uji",
            connector = connector,
            ioDispatcher = dispatcher
        )

        assertTrue(provider.connect().isSuccess)
        provider.disconnect()
        val openCountBefore = connector.openCount

        val result = provider.connect()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Provider sudah ditutup", error?.message)
        assertEquals(openCountBefore, connector.openCount)
    }

    private class FakeFtpServerState {
        val directories = linkedSetOf("/")
        val files = linkedMapOf<String, ByteArray>()
        /** Map path symlink -> isDirectoryFlag */
        val symlinks = linkedMapOf<String, Boolean>()
        val listedPaths = mutableListOf<String>()
        val activeConnections = AtomicInteger(0)
    }

    private class FakeFtpConnector(
        private val state: FakeFtpServerState,
        private val queued: MutableList<FakeFtpConnection> = mutableListOf(),
        private val errorFactory: (() -> Throwable)? = null
    ) : FtpConnector {
        var openCount: Int = 0
            private set

        override fun open(config: ServerConfig, secret: String?): FtpConnection {
            openCount++
            if (queued.isNotEmpty()) {
                val conn = queued.removeAt(0)
                conn.markOpened()
                return conn
            }
            errorFactory?.let { throw it() }
            return FakeFtpConnection(state).also { it.markOpened() }
        }
    }

    private class FakeFtpConnection(
        private val state: FakeFtpServerState
    ) : FtpConnection {
        var alive: Boolean = true
        var closed: Boolean = false
            private set
        var failNextOperation: (() -> Throwable)? = null
        private val openedFlag = AtomicBoolean(false)
        private val closedFlag = AtomicBoolean(false)

        fun markOpened() {
            if (openedFlag.compareAndSet(false, true)) {
                state.activeConnections.incrementAndGet()
            }
        }

        private fun checkFault() {
            val fault = failNextOperation
            if (fault != null) {
                failNextOperation = null
                throw fault()
            }
        }

        override fun isAlive(): Boolean = !closed && alive

        override fun list(path: String): List<FtpEntry> {
            state.listedPaths.add(path)
            checkFault()
            if (path !in state.directories) {
                throw FileNotFoundException("Folder tidak ditemukan: $path")
            }
            val prefix = if (path == "/") "/" else "$path/"
            val result = mutableListOf<FtpEntry>()

            for (dir in state.directories) {
                if (dir == "/" || dir == path) continue
                if (dir.startsWith(prefix)) {
                    val remainder = dir.removePrefix(prefix)
                    if (!remainder.contains('/')) {
                        result.add(FtpEntry(remainder, isDirectory = true, isSymlink = false, size = 0L, lastModified = 1_700_000_000_000L))
                    }
                }
            }
            for ((filePath, bytes) in state.files) {
                if (filePath.startsWith(prefix)) {
                    val remainder = filePath.removePrefix(prefix)
                    if (!remainder.contains('/')) {
                        result.add(FtpEntry(remainder, isDirectory = false, isSymlink = false, size = bytes.size.toLong(), lastModified = 1_700_000_000_000L))
                    }
                }
            }
            for ((linkPath, isDirFlag) in state.symlinks) {
                if (linkPath.startsWith(prefix)) {
                    val remainder = linkPath.removePrefix(prefix)
                    if (!remainder.contains('/')) {
                        result.add(FtpEntry(remainder, isDirectory = isDirFlag, isSymlink = true, size = 0L, lastModified = 1_700_000_000_000L))
                    }
                }
            }
            return result
        }

        override fun exists(path: String): Boolean {
            checkFault()
            return path == "/" || path in state.directories || path in state.files || path in state.symlinks
        }

        override fun mkdir(path: String) {
            checkFault()
            if (exists(path)) throw FileAlreadyExistsException(path)
            state.directories.add(path)
        }

        override fun deleteFile(path: String) {
            checkFault()
            if (state.files.remove(path) != null) return
            if (state.symlinks.remove(path) != null) return
            throw FileNotFoundException("File tidak ditemukan: $path")
        }

        override fun removeDir(path: String) {
            checkFault()
            if (path !in state.directories) {
                throw FileNotFoundException("Folder tidak ditemukan: $path")
            }
            val prefix = "$path/"
            val hasChildren = state.directories.any { it.startsWith(prefix) } ||
                state.files.keys.any { it.startsWith(prefix) } ||
                state.symlinks.keys.any { it.startsWith(prefix) }
            if (hasChildren) {
                throw IOException("Folder tidak kosong: $path")
            }
            state.directories.remove(path)
        }

        override fun rename(oldPath: String, newPath: String) {
            checkFault()
            if (exists(newPath)) throw FileAlreadyExistsException(newPath)
            val data = state.files.remove(oldPath)
            if (data != null) {
                state.files[newPath] = data
                return
            }
            if (oldPath in state.directories) {
                val prefix = "$oldPath/"
                val movedDirs = state.directories.filter { it == oldPath || it.startsWith(prefix) }
                val movedFiles = state.files.entries.filter { it.key.startsWith(prefix) }.map { it.key to it.value }
                movedDirs.forEach { state.directories.remove(it) }
                movedFiles.forEach { state.files.remove(it.first) }
                movedDirs.forEach { dir ->
                    state.directories.add(if (dir == oldPath) newPath else "$newPath/${dir.removePrefix(prefix)}")
                }
                movedFiles.forEach { (k, v) ->
                    state.files["$newPath/${k.removePrefix(prefix)}"] = v
                }
                return
            }
            throw FileNotFoundException("Sumber tidak ditemukan: $oldPath")
        }

        override fun retrieveStream(path: String): InputStream {
            checkFault()
            val data = state.files[path] ?: throw FileNotFoundException("File tidak ditemukan: $path")
            return ByteArrayInputStream(data)
        }

        override fun storeStream(path: String, overwrite: Boolean): OutputStream {
            checkFault()
            if (!overwrite && exists(path)) {
                throw FileAlreadyExistsException(path)
            }
            if (path in state.directories) {
                throw IOException("Target adalah folder: $path")
            }
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) = buffer.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = buffer.write(b, off, len)
                override fun close() {
                    state.files[path] = buffer.toByteArray()
                }
            }
        }

        override fun completePendingCommand(): Boolean = true

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                closed = true
                alive = false
                if (openedFlag.get()) {
                    state.activeConnections.decrementAndGet()
                }
            }
        }
    }
}
