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
}
