package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailTransientException
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFile : RemoteFile {
    var closed = false
    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int) = -1
    override fun close() {
        closed = true
    }
}

private class FakeSession : SmbThumbnailSession {
    override var isConnected = true
    var closed = false
    val files = mutableListOf<FakeFile>()
    override fun open(path: String) = FakeFile().also { files.add(it) }
    override fun close() {
        closed = true
    }
}

class SmbThumbnailChannelTest {
    private var time = 0L
    private var connects = 0
    private var failure: Exception? = null
    private var last = FakeSession()

    private fun channel() = SmbThumbnailChannel(
        connect = {
            connects++
            failure?.let { throw it }
            FakeSession().also { last = it }
        },
        now = { time },
        closeAsync = { it.close() }
    )

    private fun SmbThumbnailChannel.tryAcquire() = runCatching { acquire() }

    @Test
    fun `login ditolak tidak pernah dicoba lagi`() {
        failure = VfsConnectionException(ConnectionErrorKind.AUTH_FAILED, "x")
        val channel = channel()
        repeat(20) {
            assertThrows(ThumbnailTransientException::class.java) { channel.acquire() }
            time += 3_600_000
        }
        assertEquals(1, connects)
    }

    @Test
    fun `server mati diberi jeda lalu menyerah`() {
        failure = VfsConnectionException(ConnectionErrorKind.TIMEOUT, "x")
        val channel = channel()
        channel.tryAcquire()
        channel.tryAcquire()
        assertEquals(1, connects)
        repeat(20) {
            time += 30_000
            channel.tryAcquire()
        }
        assertEquals(3, connects)
    }

    @Test
    fun `satu sesi dipakai ulang, sesi macet dibuang dan sambung ulang ditunda`() {
        val channel = channel()
        val first = channel.acquire()
        assertTrue(first === channel.acquire())
        channel.failed(first)
        channel.failed(first)
        assertTrue((first as FakeSession).closed)
        channel.tryAcquire()
        assertEquals(1, connects)
        time += 30_000
        channel.acquire()
        assertEquals(2, connects)
    }

    @Test
    fun `setelah close tidak menyambung lagi`() {
        val channel = channel()
        channel.acquire()
        channel.close()
        assertTrue(last.closed)
        channel.tryAcquire()
        assertEquals(1, connects)
    }

    @Test
    fun `handle ditutup saat sukses, gagal, dan dibatalkan`() = runTest {
        val session = FakeSession()
        val config = ServerConfig(
            id = "s1", label = "s", protocol = ProtocolType.SMB, host = "h", port = 445,
            username = "u", shareName = "share"
        )
        val provider = SmbVfsProvider(config, "p", thumbnailConnector = { _, _ -> session })
        provider.readForThumbnail("/a.jpg") { }
        runCatching { provider.readForThumbnail("/a.jpg") { error("rusak") } }
        runCatching { provider.readForThumbnail("/a.jpg") { throw CancellationException() } }
        assertEquals(3, session.files.size)
        assertTrue(session.files.all { it.closed })
        // Error milik berkas tidak membuang koneksi.
        assertEquals(false, session.closed)
    }
}
