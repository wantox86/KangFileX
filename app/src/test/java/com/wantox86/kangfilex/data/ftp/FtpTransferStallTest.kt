package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.TransferStalledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * KF-36: data timeout + abort untuk transfer FTP yang stall tanpa RST.
 * Bagian atas memakai stream/koneksi palsu; bagian bawah memakai server FTP palsu di soket nyata
 * (kontrol + kanal data pasif) yang sengaja diam setelah mengirim sebagian data.
 */
class FtpTransferStallTest {

    // ---------- unit: stream ----------

    @Test(timeout = 15000)
    fun inputStreamTimeoutBecomesClearStalledErrorAndSkipsControlReply() {
        val conn = FakeConn()
        val stream = FtpInputStream(
            delegate = object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException("Read timed out")
            },
            connection = conn,
            ownsConnection = true
        )
        try {
            stream.read(ByteArray(8))
            fail("Harus melempar TransferStalledException")
        } catch (e: TransferStalledException) {
            assertTrue(e.message!!.contains("45 detik"))
        }
        stream.close()
        assertEquals("abort harus dipanggil", 1, conn.abortCount)
        assertEquals("tidak boleh menunggu balasan kontrol setelah stall", 0, conn.completeCount)
        assertEquals(1, conn.closeCount)
    }

    @Test(timeout = 15000)
    fun abortFromOtherThreadReleasesBlockedRead() {
        val gate = CountDownLatch(1)
        val conn = FakeConn(onAbort = { gate.countDown() })
        val stream = FtpInputStream(
            delegate = object : InputStream() {
                override fun read(): Int {
                    gate.await()
                    throw SocketException("Socket closed")
                }
            },
            connection = conn,
            ownsConnection = true
        )
        val error = AtomicReference<Throwable?>()
        val reader = thread { try { stream.read() } catch (t: Throwable) { error.set(t) } }
        Thread.sleep(200)
        assertTrue("read harus masih menggantung", reader.isAlive)
        stream.abort()
        reader.join(5000)
        assertFalse("read harus lepas setelah abort", reader.isAlive)
        assertTrue(error.get() is SocketException)
        stream.close() // tidak boleh menunggu server / melempar
        assertEquals(0, conn.completeCount)
    }

    @Test(timeout = 15000)
    fun outputWriteStallIsAbortedByWatchdogAfterTimeout() {
        val gate = CountDownLatch(1)
        val conn = FakeConn(timeoutMs = 300, onAbort = { gate.countDown() })
        val stream = FtpOutputStream(
            delegate = object : OutputStream() {
                override fun write(b: Int) {
                    gate.await()
                    throw SocketException("Socket closed")
                }
            },
            connection = conn,
            ownsConnection = true,
            path = "/x.bin"
        )
        val start = System.nanoTime()
        try {
            stream.write(ByteArray(4), 0, 4)
            fail("Harus melempar TransferStalledException")
        } catch (e: TransferStalledException) {
            assertTrue(e.message!!.contains("detik"))
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("stall harus dipotong cepat, elapsed=$elapsedMs", elapsedMs < 5000)
        assertEquals(1, conn.abortCount)
        try {
            stream.close()
            fail("close pasca-stall melaporkan stall")
        } catch (_: TransferStalledException) {
        }
        assertEquals("tanpa verifikasi/complete setelah stall", 0, conn.completeCount)
    }

    @Test(timeout = 15000)
    fun outputAbortFromOtherThreadReleasesBlockedWriteWithoutStalledLabel() {
        val gate = CountDownLatch(1)
        val conn = FakeConn(onAbort = { gate.countDown() })
        val stream = FtpOutputStream(
            delegate = object : OutputStream() {
                override fun write(b: Int) {
                    gate.await()
                    throw SocketException("Socket closed")
                }
            },
            connection = conn,
            ownsConnection = true
        )
        val error = AtomicReference<Throwable?>()
        val writer = thread { try { stream.write(1) } catch (t: Throwable) { error.set(t) } }
        Thread.sleep(200)
        stream.abort()
        writer.join(5000)
        assertFalse(writer.isAlive)
        assertTrue(error.get() is SocketException)
        stream.close() // abort oleh pengguna: close diam
        assertEquals(0, conn.completeCount)
    }

    // ---------- factory ----------

    @Test
    fun factorySetsDataTimeoutAndHonoursCustomValue() {
        val cfg = config(ProtocolType.FTP, 21)
        assertEquals(Duration.ofSeconds(45), FtpClientFactory.create(cfg).dataTimeout)
        assertEquals(
            Duration.ofSeconds(60),
            FtpClientFactory.create(cfg, dataTimeoutMs = 60_000L).dataTimeout
        )
        for (protocol in listOf(ProtocolType.FTPES, ProtocolType.FTPS)) {
            val c = FtpClientFactory.create(config(protocol, 990))
            assertTrue("$protocol harus FTPSClient pelacak soket data", c is TrackingFtpsClient)
            assertEquals(Duration.ofSeconds(45), c.dataTimeout)
        }
    }

    // ---------- integrasi: server FTP palsu yang diam ----------

    @Test(timeout = 30000)
    fun retrieveStallTimesOutWithClearError() {
        StallingFtpServer().use { server ->
            val conn = CommonsNetFtpConnector(1000L).open(config(ProtocolType.FTP, server.port), "pw")
            val start = System.nanoTime()
            val stream = FtpInputStream(conn.retrieveStream("/big.bin"), conn, ownsConnection = true)
            val buf = ByteArray(16)
            assertEquals(4, stream.read(buf)) // sebagian data masih sampai
            try {
                stream.read(buf)
                fail("Harus time out")
            } catch (e: TransferStalledException) {
                assertTrue(e.message!!.contains("1 detik"))
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue("timeout ~1 dtk, elapsed=$elapsedMs", elapsedMs in 800..8000)
            val closeStart = System.nanoTime()
            stream.close()
            assertTrue(
                "close tidak boleh menunggu balasan kontrol (30 dtk)",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart) < 3000
            )
        }
    }

    @Test(timeout = 30000)
    fun retrieveStallIsReleasedImmediatelyByAbort() {
        StallingFtpServer().use { server ->
            // Timeout panjang: hanya abort yang bisa melepas read.
            val conn = CommonsNetFtpConnector(120_000L).open(config(ProtocolType.FTP, server.port), "pw")
            val stream = FtpInputStream(conn.retrieveStream("/big.bin"), conn, ownsConnection = true)
            val buf = ByteArray(16)
            assertEquals(4, stream.read(buf))
            val error = AtomicReference<Throwable?>()
            val reader = thread { try { stream.read(buf) } catch (t: Throwable) { error.set(t) } }
            Thread.sleep(500)
            assertTrue("read menggantung", reader.isAlive)
            val t0 = System.nanoTime()
            stream.abort()
            reader.join(5000)
            assertFalse("read harus lepas oleh abort", reader.isAlive)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 3000)
            assertNotNull(error.get())
            assertTrue(error.get() is IOException)
            stream.close()
            assertFalse(conn.isAlive())
        }
    }

    // ---------- helper ----------

    private fun config(protocol: ProtocolType, port: Int) = ServerConfig(
        id = "kf36",
        label = "KF-36",
        protocol = protocol,
        host = "127.0.0.1",
        port = port,
        username = "u",
        passiveMode = true
    )

    private class FakeConn(
        private val timeoutMs: Long = 45_000L,
        private val onAbort: () -> Unit = {}
    ) : FtpConnection {
        @Volatile var abortCount = 0
        @Volatile var completeCount = 0
        @Volatile var closeCount = 0
        override val dataTimeoutMs: Long get() = timeoutMs
        override fun isAlive() = true
        override fun list(path: String): List<FtpEntry> = emptyList()
        override fun exists(path: String) = false
        override fun mkdir(path: String) {}
        override fun deleteFile(path: String) {}
        override fun removeDir(path: String) {}
        override fun rename(oldPath: String, newPath: String) {}
        override fun retrieveStream(path: String): InputStream = throw UnsupportedOperationException()
        override fun storeStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override fun completePendingCommand(): Boolean { completeCount++; return true }
        override fun abort() { abortCount++; onAbort() }
        override fun close() { closeCount++ }
    }

    /** Server FTP minimal (USER/PASS/TYPE/OPTS/PASV/RETR). RETR mengirim 4 byte lalu diam tanpa menutup soket. */
    private class StallingFtpServer : AutoCloseable {
        private val control = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int get() = control.localPort
        private val sockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())
        private val dataServer = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))

        init {
            thread(isDaemon = true) {
                try {
                    val s = control.accept()
                    sockets += s
                    val r = s.getInputStream().bufferedReader()
                    val w = s.getOutputStream()
                    fun say(line: String) { w.write("$line\r\n".toByteArray()); w.flush() }
                    say("220 ready")
                    while (true) {
                        val line = r.readLine() ?: break
                        val cmd = line.substringBefore(' ').uppercase()
                        when (cmd) {
                            "USER" -> say("331 need pass")
                            "PASS" -> say("230 ok")
                            "TYPE" -> say("200 ok")
                            "OPTS" -> say("200 ok")
                            "PASV" -> {
                                val p = dataServer.localPort
                                say("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                            }
                            "RETR" -> {
                                val d = dataServer.accept()
                                sockets += d
                                say("150 opening")
                                d.getOutputStream().write(byteArrayOf(1, 2, 3, 4))
                                d.getOutputStream().flush()
                                // diam: tidak kirim, tidak tutup (meniru server mati tanpa RST)
                            }
                            "QUIT" -> { say("221 bye"); break }
                            else -> say("502 no")
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        override fun close() {
            runCatching { control.close() }
            runCatching { dataServer.close() }
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        }
    }
}
