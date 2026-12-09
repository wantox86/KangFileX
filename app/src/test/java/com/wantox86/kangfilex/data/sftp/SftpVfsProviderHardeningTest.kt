package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.model.VfsFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class SftpVfsProviderHardeningTest {

    private fun TestScopeProvider(c: FakeSftpConnector, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        SftpVfsProvider(sftpConfig(), "pw", c, StandardTestDispatcher(scheduler))

    private fun hostile() = listOf("../evil", "..", ".", "", "a/b", "nul\u0000x", "ctl\u0007x", "c1\u0085x", "/abs")

    @Test
    fun listingDropsHostileEntryNamesButKeepsSafeOnes() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/d"); c.fs.file("/d/ok.txt", "1"); c.fs.file("/d/[x]*?", "2"); c.fs.file("/d/back\\slash", "3")
        hostile().forEach { c.fs.injected.add(SftpEntry(it, false, false, 1L, 0L)) }
        val p = TestScopeProvider(c, testScheduler)

        val names = p.listFiles("/d").getOrThrow().map(VfsFile::name).sorted()

        assertEquals(listOf("[x]*?", "back\\slash", "ok.txt"), names)
        assertTrue(p.listFiles("/d").getOrThrow().all { it.path.startsWith("/d/") && !it.path.contains("..") })
    }

    @Test
    fun recursiveDeleteNeverFollowsHostileEntries() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/d"); c.fs.file("/d/ok.txt", "1")
        hostile().forEach { c.fs.injected.add(SftpEntry(it, true, false, 0L, 0L)) }
        val p = TestScopeProvider(c, testScheduler)

        p.delete("/d", recursive = true)

        assertTrue("tak boleh ada operasi pada path hasil nama hostile", c.fs.ops.none { it.contains("..") || it.contains("evil") })
    }

    /** Connector yang memblokir (seperti menunggu prompt TOFU) sampai diinterupsi. */
    private class BlockingConnector : SftpConnector {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        override fun open(config: com.wantox86.kangfilex.domain.model.ServerConfig, secret: String?): SftpSessionHandle {
            entered.countDown()
            try {
                Thread.sleep(60_000)
            } catch (e: InterruptedException) {
                interrupted.set(true)
                Thread.currentThread().interrupt()
                throw e
            }
            throw IllegalStateException("tidak boleh sampai sini")
        }
    }

    @Test
    fun disconnectDoesNotWaitForPendingConnectAndAbortsIt() = runBlocking {
        val bc = BlockingConnector()
        val p = SftpVfsProvider(sftpConfig(), "pw", bc, Dispatchers.IO)
        val connect = async(Dispatchers.Default) { p.connect() }
        assertTrue(bc.entered.await(5, TimeUnit.SECONDS))

        withTimeout(5_000) {
            assertFalse("isConnected tak boleh menunggu mutex connect", p.isConnected())
            p.disconnect()
        }

        val result = withTimeout(5_000) { connect.await() }
        assertTrue("connect yang menunggu harus dibatalkan", result.isFailure)
        assertTrue("thread connect diinterupsi", bc.interrupted.get())
        assertFalse(p.isConnected())
        assertTrue("setelah disconnect tak boleh membuka sesi baru", p.listFiles("/").isFailure)
    }

    @Test
    fun isConnectedIsLiveStatusWithoutLock() = runTest {
        val c = FakeSftpConnector()
        val p = TestScopeProvider(c, testScheduler)
        assertFalse(p.isConnected())
        p.connect()
        assertTrue(p.isConnected())
        p.disconnect()
        assertFalse(p.isConnected())
    }
}
