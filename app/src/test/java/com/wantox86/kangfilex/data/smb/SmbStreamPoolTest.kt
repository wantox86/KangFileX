package com.wantox86.kangfilex.data.smb

import com.hierynomus.protocol.transport.TransportException
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SmbStreamPoolTest {
    private class Session : SmbThumbnailSession {
        override var isConnected = true
        var closed = false
        var filesClosed = 0
        var failOpen: Exception? = null
        var failRead: Exception? = null

        override fun open(path: String): RemoteFile {
            failOpen?.let { throw it }
            return object : RemoteFile {
                override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    failRead?.let { throw it }
                    if (!isConnected) throw IOException("putus")
                    return length
                }

                override fun close() {
                    filesClosed++
                }
            }
        }

        override fun close() {
            closed = true
        }
    }

    private val sessions = ArrayList<Session>()
    private var connects = 0
    private var failWith: Exception? = null
    private var now = 0L
    private val timers = ArrayList<() -> Unit>()

    private fun pool(connect: (() -> Unit)? = null) = SmbStreamPool(
        connect = {
            connects++
            connect?.invoke()
            failWith?.let { throw it }
            Session().also { sessions.add(it) }
        },
        now = { now },
        schedule = { _, action -> timers.add(action) },
        closeAsync = { it.close() }
    )

    private fun fireTimers() = timers.toList().also { timers.clear() }.forEach { it() }

    @Test
    fun allFilesShareOneLogin() {
        val pool = pool()
        val files = (1..4).map { pool.open("a.mp4") }
        assertEquals(1, connects)
        files.forEach { it.close(); it.close() }
        assertEquals(4, sessions[0].filesClosed)
        assertEquals(false, sessions[0].closed)
        // Dibuka lagi selama masa tunggu: tetap satu login.
        val again = pool.open("a.mp4")
        fireTimers()
        assertEquals(false, sessions[0].closed)
        again.close()
        fireTimers()
        assertEquals(true, sessions[0].closed)
        assertEquals(1, connects)
    }

    @Test
    fun concurrentFirstOpensConnectOnce() {
        val gate = CountDownLatch(1)
        val pool = pool { gate.await(5, TimeUnit.SECONDS) }
        val threads = (1..4).map { thread { pool.open("a.mp4") } }
        Thread.sleep(100)
        gate.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, connects)
    }

    @Test
    fun rejectedLoginIsNeverRetried() {
        val rejected = VfsConnectionException(ConnectionErrorKind.AUTH_FAILED, "Login gagal")
        failWith = rejected
        val pool = pool()
        repeat(5) {
            assertSame(rejected, assertThrows(IOException::class.java) { pool.open("a") })
            now += 600_000
        }
        assertEquals(1, connects)
    }

    @Test
    fun waitersShareAFailedConnectInsteadOfRetrying() {
        val gate = CountDownLatch(1)
        failWith = VfsConnectionException(ConnectionErrorKind.UNREACHABLE, "mati")
        val pool = pool { gate.await(5, TimeUnit.SECONDS) }
        val threads = (1..4).map { thread { runCatching { pool.open("a") } } }
        Thread.sleep(200)
        gate.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, connects)
    }

    @Test
    fun networkFailuresCoolDownThenRecover() {
        failWith = VfsConnectionException(ConnectionErrorKind.TIMEOUT, "timeout")
        val pool = pool()
        repeat(6) { assertThrows(IOException::class.java) { pool.open("a") } }
        assertEquals(3, connects)
        now += 60_000
        failWith = null
        pool.open("a")
        assertEquals(4, connects)
    }

    @Test
    fun reconnectsAreCappedPerWindow() {
        val pool = pool()
        repeat(8) {
            pool.open("a")
            sessions.last().isConnected = false
        }
        assertThrows(IOException::class.java) { pool.open("a") }
        assertEquals(8, connects)
        now += 5 * 60_000
        pool.open("a")
        assertEquals(9, connects)
    }

    @Test
    fun brokenSharedSessionIsReplacedOnce() {
        val pool = pool()
        val first = pool.open("a")
        val second = pool.open("a")
        sessions[0].isConnected = false
        assertThrows(IOException::class.java) { first.read(0, ByteArray(1), 0, 1) }
        assertThrows(IOException::class.java) { second.read(0, ByteArray(1), 0, 1) }
        first.close()
        second.close()
        pool.open("a")
        pool.open("a")
        assertEquals(2, connects)
        assertEquals(true, sessions[0].closed)
    }

    @Test
    fun missingFileKeepsTheSession() {
        val pool = pool()
        pool.open("a")
        sessions[0].failOpen = RuntimeException("tidak ada")
        assertThrows(IOException::class.java) { pool.open("b") }
        sessions[0].failOpen = null
        pool.open("a")
        assertEquals(1, connects)
    }

    @Test
    fun closeStopsEverythingAndNotifies() {
        val pool = pool()
        pool.open("a")
        var notified = 0
        pool.addCloseListener { notified++ }
        pool.close()
        pool.close()
        pool.addCloseListener { notified++ }
        assertEquals(2, notified)
        assertEquals(true, sessions[0].closed)
        assertThrows(IOException::class.java) { pool.open("a") }
        assertEquals(1, connects)
    }

    @Test
    fun sessionArrivingAfterCloseIsDiscarded() {
        val gate = CountDownLatch(1)
        val pool = pool { gate.await(5, TimeUnit.SECONDS) }
        var error: Throwable? = null
        val opening = thread { error = runCatching { pool.open("a") }.exceptionOrNull() }
        Thread.sleep(100)
        pool.close()
        gate.countDown()
        opening.join(5_000)
        assertEquals(true, error is IOException)
        assertEquals(true, sessions[0].closed)
    }

    /** Seperti smbj: InterruptedException dibungkus TransportException. */
    private fun smbjInterrupt() = TransportException(InterruptedException())

    @Test
    fun interruptedReadKeepsSharedSession() {
        val pool = pool()
        val first = pool.open("a.mp4")
        val second = pool.open("a.mp4")
        sessions[0].failRead = smbjInterrupt()
        assertThrows(TransportException::class.java) { first.read(0, ByteArray(1), 0, 1) }
        first.close()
        sessions[0].failRead = null
        assertEquals(1, second.read(0, ByteArray(1), 0, 1))
        pool.open("a.mp4")
        assertEquals(1, connects)
        assertEquals(false, sessions[0].closed)
    }

    @Test
    fun interruptedConnectIsNotPermanent() {
        val pool = pool()
        failWith = VfsConnectionException(ConnectionErrorKind.UNKNOWN, cause = smbjInterrupt())
        repeat(4) { assertThrows(IOException::class.java) { pool.open("a.mp4") } }
        failWith = null
        pool.open("a.mp4")
        assertEquals(5, connects)
    }
}
