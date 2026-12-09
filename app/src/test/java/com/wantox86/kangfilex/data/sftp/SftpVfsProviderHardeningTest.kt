package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.model.VfsFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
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

    /** Sesi fake yang menjalankan hook di titik tertentu (mensimulasikan disconnect() menyalip di tengah operasi). */
    private class HookSession(private val inner: FakeSftpSession) : SftpSessionHandle {
        @Volatile var onIsAlive: (() -> Unit)? = null
        @Volatile var onOpenChannel: (() -> Unit)? = null
        @Volatile var failFirstOpen: java.io.IOException? = null
        override fun isAlive(): Boolean {
            onIsAlive?.let { onIsAlive = null; it() }
            return true
        }
        override fun openChannel(): SftpChannel {
            failFirstOpen?.let { failFirstOpen = null; onOpenChannel?.let { h -> onOpenChannel = null; h() }; throw it }
            val ch = inner.openChannel()
            onOpenChannel?.let { onOpenChannel = null; it() }
            return ch
        }
        override fun close() = inner.close()
        val raw get() = inner
    }

    private class HookConnector(val fs: FakeSftpFs = FakeSftpFs()) : SftpConnector {
        val sessions = java.util.concurrent.CopyOnWriteArrayList<HookSession>()
        override fun open(config: com.wantox86.kangfilex.domain.model.ServerConfig, secret: String?): SftpSessionHandle =
            HookSession(FakeSftpSession(fs)).also { sessions.add(it) }
    }

    private fun anyOpenHandle(c: HookConnector) =
        c.sessions.any { !it.raw.closed } || c.sessions.any { s -> s.raw.channels.any { !it.closed } }

    @Test
    fun disconnectBetweenSessionCheckAndOpenDedicatedChannelGivesClearErrorNotNpe() = runBlocking {
        val c = HookConnector()
        val p = SftpVfsProvider(sftpConfig(), "pw", c, Dispatchers.IO)
        assertTrue(p.connect().isSuccess)
        // isAlive() berikutnya (di openDedicatedChannel) disconnect dulu: session menjadi null sebelum dipakai.
        c.sessions.single().onIsAlive = { runBlocking { p.disconnect() } }

        val e = runCatching { p.openInputStream("/x") }.exceptionOrNull()

        assertTrue("harus IOException jelas, bukan NPE: $e", e is java.io.IOException)
        assertEquals("Provider sudah ditutup", e!!.message)
        assertFalse("tak ada handle tersisa", anyOpenHandle(c))
    }

    @Test
    fun disconnectDuringOpenChannelLeavesNoHandlesAndClearError() = runBlocking {
        val c = HookConnector()
        // Disconnect terjadi tepat saat kanal kontrol pertama dibuka.
        val opened = java.util.concurrent.atomic.AtomicReference<HookSession?>()
        val e = runCatching {
            // pasang hook lewat sesi pertama sebelum connect menggunakannya
            val hooked = object : SftpConnector {
                override fun open(config: com.wantox86.kangfilex.domain.model.ServerConfig, secret: String?): SftpSessionHandle =
                    c.open(config, secret).also {
                        val hs = it as HookSession
                        opened.set(hs)
                        hs.onOpenChannel = { disconnectOffThread(p2.get()!!) }
                    }
            }
            val provider = SftpVfsProvider(sftpConfig(), "pw", hooked, Dispatchers.IO)
            p2.set(provider)
            provider.connect().getOrThrow()
        }.exceptionOrNull()

        assertTrue("galat harus IOException jelas: $e", e is java.io.IOException)
        assertEquals("Provider sudah ditutup", e!!.message)
        assertFalse("tak ada sesi/kanal hidup tersisa", anyOpenHandle(c))
        assertEquals(1, c.sessions.size)
    }

    /** Disconnect dari thread lain; thread pemanggil (yang dalam keadaan "connecting") bisa diinterupsi, jadi join tahan interupsi. */
    private fun disconnectOffThread(p: SftpVfsProvider) {
        val t = Thread { runBlocking { p.disconnect() } }
        t.start()
        while (t.isAlive) try { t.join() } catch (_: InterruptedException) { }
    }

    private val p2 = java.util.concurrent.atomic.AtomicReference<SftpVfsProvider?>()

    @Test
    fun disconnectDuringFailedOpenChannelDoesNotOpenReplacementSession() = runBlocking {
        val c = HookConnector()
        val hooked = object : SftpConnector {
            override fun open(config: com.wantox86.kangfilex.domain.model.ServerConfig, secret: String?): SftpSessionHandle =
                c.open(config, secret).also {
                    val hs = it as HookSession
                    if (c.sessions.size == 1) {
                        hs.failFirstOpen = java.io.IOException("channel open failed")
                        hs.onOpenChannel = { disconnectOffThread(p2.get()!!) }
                    }
                }
        }
        val provider = SftpVfsProvider(sftpConfig(), "pw", hooked, Dispatchers.IO)
        p2.set(provider)

        val e = runCatching { provider.connect().getOrThrow() }.exceptionOrNull()

        assertTrue("$e", e is java.io.IOException)
        assertEquals("Provider sudah ditutup", e!!.message)
        assertEquals("tak boleh membuka sesi pengganti setelah disconnect", 1, c.sessions.size)
        assertFalse(anyOpenHandle(c))
    }

    @Test
    fun disconnectStillClosesHandlesWhenCallerIsAlreadyCancelled() = runBlocking {
        val c = FakeSftpConnector()
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val p = SftpVfsProvider(sftpConfig(), "pw", c, exec.asCoroutineDispatcher())
            assertTrue(p.connect().isSuccess)
            // Tahan thread I/O supaya pembatalan pemanggil pasti terjadi SEBELUM blok penutupan sempat jalan.
            val gate = CountDownLatch(1)
            exec.submit { gate.await() }

            val j = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { p.disconnect() }
            j.cancel()
            gate.countDown()
            j.join()

            assertTrue("sesi harus tertutup walau pemanggil dibatalkan", c.sessions.single().closed)
            assertFalse(p.isConnected())
        } finally {
            exec.shutdownNow()
        }
    }
}
