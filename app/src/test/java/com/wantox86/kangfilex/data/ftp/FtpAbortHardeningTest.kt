package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.AbortIoOnCancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** KF-38: abort hanya mengenai koneksi operasi yang dibatalkan; connect/buka yang menggantung bisa diputus. */
class FtpAbortHardeningTest {

    private val config = ServerConfig("kf38", "KF-38", ProtocolType.FTP, "127.0.0.1", 21, username = "u")

    private class Conn(
        private val hangOn: String? = null,
        private val release: CountDownLatch? = null
    ) : FtpConnection {
        val entered = CountDownLatch(1)
        private val gate = CountDownLatch(1)
        @Volatile var aborted = false
        @Volatile var closed = false

        private fun maybeHang(op: String) {
            if (op != hangOn) return
            entered.countDown()
            if (release != null) {
                while (!release.await(10, TimeUnit.MILLISECONDS)) if (aborted) break
            } else {
                gate.await()
            }
            if (aborted) throw java.net.SocketException("Socket closed")
        }

        override fun isAlive(): Boolean { maybeHang("alive"); return !aborted && !closed }
        override fun list(path: String): List<FtpEntry> {
            maybeHang("list"); return listOf(FtpEntry("a.bin", false, false, 1L, 0L))
        }
        override fun exists(path: String) = true
        override fun mkdir(path: String) {}
        override fun deleteFile(path: String) { maybeHang("delete") }
        override fun removeDir(path: String) {}
        override fun rename(oldPath: String, newPath: String) {}
        override fun retrieveStream(path: String): InputStream { maybeHang("retr"); return ByteArrayInputStream(ByteArray(1)) }
        override fun storeStream(path: String, overwrite: Boolean): OutputStream { maybeHang("stor"); return ByteArrayOutputStream() }
        override fun completePendingCommand() = true
        override fun abort() { aborted = true; gate.countDown() }
        override fun close() { closed = true }
    }

    private fun CountDownLatch.awaitOrFail() = assertTrue("tidak pernah masuk ke I/O blocking", await(5, TimeUnit.SECONDS))

    // ---------- item 1: abort hanya koneksi milik operasi yang dibatalkan ----------

    @Test(timeout = 30000)
    fun cancellingCleanupThatWaitsForMutexDoesNotAbortOtherOperation() = runBlocking {
        val release = CountDownLatch(1)
        val conn = Conn(hangOn = "list", release = release)
        val provider = FtpVfsProvider(config, "pw", connector = { _, _ -> conn })
        provider.connect().getOrThrow()
        val ui = async(Dispatchers.Default) { provider.listFiles("/") }
        conn.entered.awaitOrFail()
        val cleanup = CoroutineScope(Dispatchers.IO + AbortIoOnCancel).launch { provider.delete("/a.bin", false) }
        Thread.sleep(200) // cleanup antre di mutex
        withTimeout(5_000) { cleanup.cancelAndJoin() }
        assertFalse("koneksi milik listFiles tidak boleh diputus", conn.aborted)
        release.countDown()
        assertTrue(withTimeout(5_000) { ui.await() }.isSuccess)
    }

    @Test(timeout = 30000)
    fun cancellingCleanupAbortsItsOwnHangingDelete() = runBlocking {
        for (hang in listOf("delete", "list", "alive")) {
            val first = Conn(hangOn = hang)
            val conns = Collections.synchronizedList(mutableListOf<Conn>())
            val provider = FtpVfsProvider(config, "pw", connector = { _, _ ->
                (if (conns.isEmpty()) first else Conn()).also { conns.add(it) }
            })
            provider.connect().getOrThrow()
            val cleanup = CoroutineScope(Dispatchers.IO + AbortIoOnCancel).launch { provider.delete("/a.bin", false) }
            first.entered.awaitOrFail()
            withTimeout(5_000) { cleanup.cancelAndJoin() }
            assertTrue("$hang: koneksi cleanup harus diputus", first.aborted)
            assertEquals("$hang: tidak reconnect/ulang setelah diputus", 1, conns.size)
            assertTrue(withTimeout(5_000) { provider.listFiles("/") }.isSuccess)
        }
    }

    @Test(timeout = 30000)
    fun cancellingOrdinaryOperationDoesNotAbortControl() = runBlocking {
        val release = CountDownLatch(1)
        val conn = Conn(hangOn = "delete", release = release)
        val provider = FtpVfsProvider(config, "pw", connector = { _, _ -> conn })
        provider.connect().getOrThrow()
        val job = launch(Dispatchers.Default) { provider.delete("/a.bin", false) }
        conn.entered.awaitOrFail()
        job.cancel()
        Thread.sleep(100)
        assertFalse(conn.aborted)
        release.countDown()
        job.join()
    }

    // ---------- item 4: menunggu balasan 150 ----------

    @Test(timeout = 30000)
    fun cancellingOpenStreamAbortsDedicatedConnection() = runBlocking {
        for (hang in listOf("retr", "stor")) {
            val conn = Conn(hangOn = hang)
            val provider = FtpVfsProvider(config, "pw", connector = { _, _ -> conn })
            val job = async(Dispatchers.Default) {
                if (hang == "retr") provider.openInputStream("/a.bin").close()
                else provider.openOutputStream("/a.bin", true).close()
            }
            conn.entered.awaitOrFail()
            job.cancel()
            try {
                withTimeout(5_000) { job.await() }
                throw AssertionError("harus batal")
            } catch (_: CancellationException) {
            }
            assertTrue(conn.aborted)
            assertTrue(conn.closed)
        }
    }

    // ---------- item 2: connect menggantung ----------

    private class HangingConnector : FtpConnector {
        val entered = CountDownLatch(1)
        private val gate = CountDownLatch(1)
        override fun open(config: ServerConfig, secret: String?): FtpConnection = error("harus pakai varian bersinyal")
        override fun open(config: ServerConfig, secret: String?, signal: FtpAbortSignal): FtpConnection {
            signal.onAbort { gate.countDown() }
            entered.countDown()
            gate.await()
            throw IOException("connect diputus")
        }
    }

    @Test(timeout = 30000)
    fun cancellingHangingConnectReleasesMutex() = runBlocking {
        val connector = HangingConnector()
        val provider = FtpVfsProvider(config, "pw", connector = connector)
        val job = async(Dispatchers.Default) { provider.connect() }
        connector.entered.awaitOrFail()
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
        assertFalse(withTimeout(5_000) { provider.isConnected() })
    }

    @Test(timeout = 30000)
    fun disconnectAbortsHangingConnect() = runBlocking {
        for (dedicated in listOf(false, true)) {
            val connector = HangingConnector()
            val provider = FtpVfsProvider(config, "pw", connector = connector)
            val job = async(Dispatchers.Default) {
                runCatching { if (dedicated) provider.openInputStream("/a").close() else provider.connect().getOrThrow() }
            }
            connector.entered.awaitOrFail()
            withTimeout(5_000) { provider.disconnect() }
            val result = withTimeout(5_000) { job.await() }
            assertEquals("Provider sudah ditutup", result.exceptionOrNull()?.message)
        }
    }

    /** commons-net asli: server menerima TCP tetapi tak pernah mengirim banner. */
    @Test(timeout = 30000)
    fun realClientHangingOnBannerIsReleasedByCancel() = runBlocking {
        for (protocol in listOf(ProtocolType.FTP, ProtocolType.FTPS)) {
            SilentServer().use { server ->
                val provider = FtpVfsProvider(config.copy(protocol = protocol, port = server.port), "pw")
                val job = async(Dispatchers.Default) { provider.connect() }
                server.accepted.awaitOrFail()
                Thread.sleep(200)
                val start = System.nanoTime()
                job.cancel()
                withTimeout(5_000) { job.join() }
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000)
                assertTrue("soket client harus tertutup", server.awaitClientClose())
            }
        }
    }

    @Test
    fun abortSignalAndSocketFactoryCoverLateRegistration() {
        var ran = 0
        FtpAbortSignal().apply { abort(); onAbort { ran++ } }
        assertEquals(1, ran)
        val registry = SocketRegistry()
        val factory = registry.wrap(javax.net.SocketFactory.getDefault())
        registry.closeAll()
        assertTrue("soket yang dibuat setelah abort harus langsung tertutup", factory.createSocket().isClosed)
    }

    // ---------- item 4: watchdog tidak bocor ----------

    @Test(timeout = 30000)
    fun watchdogLeavesNoTaskWhenStreamIsNeverClosed() {
        val before = FtpOutputStream.pendingWatchdogTasks
        val streams = List(20) { FtpOutputStream(ByteArrayOutputStream(), Conn(), ownsConnection = true) }
        streams.forEach { it.write(ByteArray(8)) }
        assertEquals(before, FtpOutputStream.pendingWatchdogTasks)
    }

    private class SilentServer : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val accepted = CountDownLatch(1)
        @Volatile private var socket: Socket? = null
        private val closedByClient = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                runCatching {
                    val s = server.accept()
                    socket = s
                    accepted.countDown()
                    val input = s.getInputStream()
                    runCatching { while (input.read() != -1) Unit } // FTPS mengirim ClientHello dulu
                    closedByClient.countDown()
                }
            }
        }

        fun awaitClientClose() = closedByClient.await(3, TimeUnit.SECONDS)

        override fun close() {
            runCatching { socket?.close() }
            runCatching { server.close() }
        }
    }
}
