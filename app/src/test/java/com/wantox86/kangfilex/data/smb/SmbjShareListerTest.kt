package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.net.SocketTimeoutException
import java.net.SocketException
import java.net.SocketAddress
import java.net.Socket
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import java.net.InetAddress
import java.net.ServerSocket

class SmbjShareListerTest {

    @Test
    fun cancelDuringConnectNeverAuthenticates() {
        val job = Job()
        var authenticated = false
        assertThrows(CancellationException::class.java) {
            connectThenAuthenticate(job, connect = { job.cancel() }, authenticate = { authenticated = true })
        }
        assertFalse(authenticated)
    }

    @Test
    fun silentServerIsCutOffByTotalTimeout() = runBlocking {
        // Menerima TCP tetapi tidak pernah menjawab; timeout per paket smbj jauh lebih panjang (15 s).
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val config = ServerConfig(
                id = "t",
                label = "t",
                protocol = ProtocolType.SMB,
                host = "127.0.0.1",
                port = server.localPort,
                anonymous = true
            )
            val started = System.nanoTime()
            val error = runCatching {
                SmbjShareLister(totalTimeoutMillis = 500).listShares(config, null)
            }.exceptionOrNull()
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertEquals(ConnectionErrorKind.TIMEOUT, (error as VfsConnectionException).kind)
            assertTrue("terlalu lama: $elapsedMillis ms", elapsedMillis < 8_000)
        }
    }

    /** Socket yang connect-nya menggantung (seperti host yang membuang SYN) sampai ditutup. */
    private class BlackholeSocket : Socket() {
        val connecting = CountDownLatch(1)
        private val closing = CountDownLatch(1)

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            connecting.countDown()
            val closed = closing.await(HANG_MILLIS, TimeUnit.MILLISECONDS)
            throw if (closed) SocketException("Socket closed") else SocketTimeoutException("connect timed out")
        }

        override fun close() {
            closing.countDown()
            super.close()
        }
    }

    private fun unreachable() = ServerConfig(
        id = "t",
        label = "t",
        protocol = ProtocolType.SMB,
        host = "127.0.0.1",
        port = 445,
        anonymous = true
    )

    @Test
    fun totalTimeoutInterruptsHangingTcpConnect() = runBlocking {
        val lister = SmbjShareLister(totalTimeoutMillis = 300, newSocket = ::BlackholeSocket)
        val started = System.nanoTime()
        val error = runCatching { lister.listShares(unreachable(), null) }.exceptionOrNull()
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(ConnectionErrorKind.TIMEOUT, (error as VfsConnectionException).kind)
        assertTrue("terlalu lama: $elapsedMillis ms", elapsedMillis < HANG_MILLIS / 2)
    }

    @Test
    fun cancelDuringTcpConnectReleasesTheThread() = runBlocking {
        val socket = BlackholeSocket()
        val lister = SmbjShareLister(newSocket = { socket })
        val job = launch(Dispatchers.Default) { lister.listShares(unreachable(), null) }
        assertTrue(socket.connecting.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        // join() baru selesai setelah blok I/O kembali, yaitu setelah thread-nya lepas.
        job.cancelAndJoin()
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue("thread tertahan: $elapsedMillis ms", elapsedMillis < HANG_MILLIS / 2)
    }

    private companion object {
        const val HANG_MILLIS = 8_000L
    }
}
