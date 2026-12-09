package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketException
import java.nio.file.FileAlreadyExistsException

private suspend inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
    try {
        block()
    } catch (t: Throwable) {
        if (t is T) return t
        throw AssertionError("Diharapkan ${T::class.java.simpleName}, dapat $t", t)
    }
    throw AssertionError("Diharapkan ${T::class.java.simpleName}, tidak ada exception")
}

@OptIn(ExperimentalCoroutinesApi::class)
class SftpVfsProviderTest {

    private fun TestScope.provider(
        connector: FakeSftpConnector,
        secret: String? = "pw"
    ) = SftpVfsProvider(sftpConfig(), secret, connector, StandardTestDispatcher(testScheduler))

    @Test
    fun connectOpensSessionAndIsConnected() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)

        assertTrue(p.connect().isSuccess)

        assertTrue(p.isConnected())
        assertEquals(1, c.opens.get())
        assertEquals("pw", c.lastSecret)
    }

    @Test
    fun connectFailureKeepsConnectionExceptionKind() = runTest {
        val c = FakeSftpConnector().apply {
            failWith = VfsConnectionException(ConnectionErrorKind.HOST_KEY_REJECTED)
        }
        val result = provider(c).connect()

        val e = result.exceptionOrNull() as VfsConnectionException
        assertEquals(ConnectionErrorKind.HOST_KEY_REJECTED, e.kind)
    }

    @Test
    fun unexpectedConnectorErrorBecomesUnknownConnectionExceptionWithoutLeakingSecret() = runTest {
        val c = FakeSftpConnector().apply { failWith = IllegalStateException("boom pw-rahasia") }
        val p = provider(c, secret = "pw-rahasia")

        val e = p.connect().exceptionOrNull() as VfsConnectionException

        assertEquals(ConnectionErrorKind.UNKNOWN, e.kind)
        assertFalse(e.message.orEmpty().contains("pw-rahasia"))
        assertNull("cause yang memuat secret harus dibuang", e.cause)
    }

    @Test
    fun blankHostIsConfigInvalid() = runTest {
        val p = SftpVfsProvider(
            sftpConfig().copy(host = " "), "pw", FakeSftpConnector(), StandardTestDispatcher(testScheduler)
        )
        val e = p.connect().exceptionOrNull() as VfsConnectionException
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, e.kind)
    }

    @Test
    fun listFilesMapsEntriesWithJoinedPathsAndProviderId() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/docs"); c.fs.file("/docs/a.txt", "abc"); c.fs.dir("/docs/sub")
        val p = provider(c)
        p.connect()

        val list = p.listFiles("/docs").getOrThrow().sortedBy { it.name }

        assertEquals(listOf("a.txt", "sub"), list.map { it.name })
        assertEquals("/docs/a.txt", list[0].path)
        assertEquals(3L, list[0].size)
        assertTrue(list[1].isDirectory)
        assertEquals("srv1", list[0].providerId)
    }

    @Test
    fun listFilesWorksWithoutExplicitConnectAndAtRoot() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/x.bin")
        val p = provider(c)

        assertEquals(listOf("/x.bin"), p.listFiles("/").getOrThrow().map { it.path })
        assertEquals(1, c.opens.get())
    }

    @Test
    fun pathsWithSpacesAndUnicodeArePassedVerbatim() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/Foto Liburan"); c.fs.file("/Foto Liburan/pantai ☀ 日本.jpg", "x")
        val p = provider(c)

        val list = p.listFiles("/Foto Liburan").getOrThrow()
        assertEquals("/Foto Liburan/pantai ☀ 日本.jpg", list.single().path)
        assertTrue(p.exists("/Foto Liburan/pantai ☀ 日本.jpg"))
        assertTrue(c.fs.ops.contains("list /Foto Liburan"))
    }

    @Test
    fun backslashIsLiteralNotSeparatorUnlikeFtp() = runTest {
        assertEquals("/a\\b/c", SftpPaths.normalize("/a\\b//c/"))
    }

    @Test
    fun parentTraversalIsRejectedEverywhere() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        p.connect()

        assertTrue(p.listFiles("/a/../etc").isFailure)
        assertTrue(p.delete("/../x", true).isFailure)
        assertTrue(p.rename("/a", "/b/../../c").isFailure)
        assertThrows(IllegalArgumentException::class.java) { SftpPaths.normalize("../x") }
        assertEquals("/", SftpPaths.normalize(""))
        assertEquals("/a/b", SftpPaths.normalize("a/./b"))
    }

    @Test
    fun existsRootIsTrueAndMissingIsFalse() = runTest {
        val p = provider(FakeSftpConnector())
        assertTrue(p.exists("/"))
        assertFalse(p.exists("/nope"))
    }

    @Test
    fun createDirectoryFailsWhenAlreadyExists() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/d")
        val p = provider(c)

        assertTrue(p.createDirectory("/d").exceptionOrNull() is FileAlreadyExistsException)
        assertTrue(p.createDirectory("/e").isSuccess)
        assertTrue(c.fs.nodes["/e"]!!.isDir)
        assertTrue(p.createDirectory("/").isFailure)
    }

    @Test
    fun deleteRecursiveRemovesTreeButDoesNotFollowSymlinkDirs() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/t"); c.fs.file("/t/a"); c.fs.dir("/t/s"); c.fs.file("/t/s/b")
        c.fs.link("/t/l", toDir = true)
        val p = provider(c)

        assertTrue(p.delete("/t", recursive = true).isSuccess)

        assertFalse(c.fs.nodes.containsKey("/t"))
        assertFalse(c.fs.nodes.containsKey("/t/l"))
        assertFalse("symlink tidak boleh di-list/rekursi", c.fs.ops.any { it == "list /t/l" })
    }

    @Test
    fun deleteNonRecursiveNonEmptyFolderFailsAndMissingIsNotFound() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/t"); c.fs.file("/t/a")
        val p = provider(c)

        assertTrue(p.delete("/t", recursive = false).exceptionOrNull() is IOException)
        assertTrue(c.fs.nodes.containsKey("/t/a"))
        assertTrue(p.delete("/zzz", false).exceptionOrNull() is FileNotFoundException)
        assertTrue(p.delete("/", true).isFailure)
    }

    @Test
    fun renameMovesNode() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/a")
        val p = provider(c)

        assertTrue(p.rename("/a", "/b").isSuccess)
        assertTrue(c.fs.nodes.containsKey("/b"))
    }

    @Test
    fun uploadThenDownloadRoundTripAndVerifySize() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val payload = ByteArray(300_000) { (it % 251).toByte() }

        p.openOutputStream("/up.bin", overwrite = true).use { it.write(payload) }
        val back = p.openInputStream("/up.bin").use { it.readBytes() }

        assertTrue(payload.contentEquals(back))
        assertTrue(c.fs.ops.contains("size /up.bin"))
    }

    @Test
    fun streamsUseDedicatedChannelsClosedOnClose() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/f", "hi")
        val p = provider(c)
        p.connect()
        val session = c.sessions.single()
        val control = session.channels.single()

        val input = p.openInputStream("/f")
        val dedicated = session.channels.last()
        assertTrue("stream harus di kanal terpisah dari kontrol", dedicated !== control)
        assertFalse(dedicated.closed)
        input.close()
        assertTrue(dedicated.closed)
        assertFalse("kanal kontrol tidak ikut tertutup", control.closed)
    }

    @Test
    fun uploadWithOverwriteFalseOnExistingFileFailsAndLeavesChannelClosed() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/x", "old")
        val p = provider(c)

        expectThrows<FileAlreadyExistsException> { p.openOutputStream("/x", overwrite = false) }
        assertEquals("old", String(c.fs.nodes["/x"]!!.data))
        assertTrue(c.sessions.single().channels.last().closed)
    }

    @Test
    fun uploadSizeMismatchThrowsAndDeletesPartialFile() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val out = p.openOutputStream("/m", overwrite = true)
        c.sessions.single().channels.last().forcedSize = 3L

        out.write(ByteArray(10))
        val e = assertThrows(IOException::class.java) { out.close() }

        assertTrue(e.message.orEmpty().contains("3"))
        assertFalse("file parsial harus dihapus", c.fs.nodes.containsKey("/m"))
    }

    @Test
    fun uploadMissingAfterCloseIsUnverifiedAndNotDeleted() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val out = p.openOutputStream("/m", overwrite = true)
        c.sessions.single().channels.last().sizeThrows = FileNotFoundException("gone")

        out.write(ByteArray(4))
        assertThrows(UploadUnverifiedException::class.java) { out.close() }
        assertTrue("tidak boleh ada delete bila belum terbukti parsial", c.fs.ops.none { it.startsWith("rm ") })
    }

    @Test
    fun uploadVerificationFailureForOtherReasonsIsUnverifiedNotSilentlySkipped() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val out = p.openOutputStream("/m", overwrite = true)
        c.sessions.single().channels.last().sizeThrows = IOException("stat unsupported")

        out.write(ByteArray(4))
        assertThrows(UploadUnverifiedException::class.java) { out.close() }
        assertTrue("tidak boleh menghapus bila belum terbukti parsial", c.fs.ops.none { it.startsWith("rm ") })
    }

    @Test
    fun failedWriteSkipsVerificationAndLeavesCleanupToCaller() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val out = p.openOutputStream("/m", overwrite = true)
        c.sessions.single().channels.last().writeThrows = IOException("net down")

        assertThrows(IOException::class.java) { out.write(ByteArray(4)) }
        out.close()

        assertTrue(c.fs.ops.none { it == "size /m" })
        assertTrue(c.sessions.single().channels.last().closed)
    }

    @Test
    fun doubleCloseIsIdempotent() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        val out = p.openOutputStream("/m", overwrite = true)
        out.write(1)
        out.close()
        out.close()
        assertEquals(1, c.fs.ops.count { it == "size /m" })
    }

    @Test
    fun deadSessionIsReopenedOnNextOperation() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/a")
        val p = provider(c)
        p.connect()
        c.sessions.single().alive = false

        assertEquals(1, p.listFiles("/").getOrThrow().size)

        assertEquals(2, c.opens.get())
        assertTrue(p.isConnected())
    }

    @Test
    fun connectionDropMidOperationRetriesExactlyOnce() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/a")
        val p = provider(c)
        p.connect()
        c.sessions.single().channels.single().failNextOpWith = SocketException("reset")

        assertEquals(1, p.listFiles("/").getOrThrow().size)
        assertEquals(2, c.opens.get())
    }

    @Test
    fun persistentDropDoesNotLoopForever() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        p.connect()
        c.sessions.single().channels.single().failNextOpWith = SocketException("reset")
        c.failWith = VfsConnectionException(ConnectionErrorKind.UNREACHABLE)

        val result = p.listFiles("/")

        assertTrue(result.exceptionOrNull() is VfsConnectionException)
        assertTrue("percobaan buka ulang dibatasi", c.opens.get() <= 3)
    }

    @Test
    fun nonDropIoErrorIsNotRetried() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        p.connect()
        c.sessions.single().channels.single().failNextOpWith = IOException("izin ditolak")

        assertTrue(p.listFiles("/").isFailure)
        assertEquals(1, c.opens.get())
    }

    @Test
    fun disconnectClosesEverythingAndRejectsFurtherUse() = runTest {
        val c = FakeSftpConnector()
        c.fs.file("/f", "x")
        val p = provider(c)
        p.connect()
        val input = p.openInputStream("/f")
        val session = c.sessions.single()

        p.disconnect()

        assertTrue(session.closed)
        assertTrue(session.channels.all { it.closed })
        assertFalse(p.isConnected())
        assertTrue(p.listFiles("/").isFailure)
        assertFalse(p.exists("/f"))
        input.close()
    }

    @Test
    fun disconnectClearsSecretSoReconnectCannotReuseIt() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c, secret = "pw")
        p.connect()
        p.disconnect()
        assertTrue(p.connect().isFailure)
        assertEquals(1, c.opens.get())
    }

    @Test
    fun toStringDoesNotLeakSecret() = runTest {
        val p = provider(FakeSftpConnector(), secret = "pw-rahasia")
        assertFalse(p.toString().contains("pw-rahasia"))
        assertTrue(p.toString().startsWith("SftpVfsProvider"))
    }

    @Test
    fun openInputStreamOnRootIsRejected() = runTest {
        val p = provider(FakeSftpConnector())
        expectThrows<IOException> { p.openInputStream("/") }
    }

    @Test
    fun sameInstanceIsReturnedForUnchangedConnection() = runTest {
        val c = FakeSftpConnector()
        val p = provider(c)
        p.connect()
        val first = c.sessions.single().channels.single()
        p.listFiles("/")
        p.listFiles("/")
        assertSame(first, c.sessions.single().channels.single())
        assertEquals(1, c.opens.get())
    }
}
