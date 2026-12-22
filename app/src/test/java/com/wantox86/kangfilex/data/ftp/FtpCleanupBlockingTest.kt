package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * KF-36 ronde 2: cleanup file parsial lewat koneksi kontrol FTP yang BLOCKING sungguhan (bukan delay kooperatif).
 * Batas waktu cleanup harus benar-benar membatasi: koneksi kontrol di-abort, mutex provider terlepas,
 * dan operasi FTP berikutnya di provider yang sama tidak tertahan.
 */
class FtpCleanupBlockingTest {

    private class HangingControl(private val state: State) : FtpConnection {
        private val gate = CountDownLatch(1)
        @Volatile var aborted = false
        override fun isAlive() = !aborted
        private fun maybeBlock() {
            if (state.hang.get()) {
                state.blockedCalls.countDown()
                // Blocking murni (tidak peka coroutine); hanya lepas bila koneksi di-abort.
                gate.await()
                throw SocketException("Socket closed (abort)")
            }
        }
        override fun list(path: String): List<FtpEntry> {
            maybeBlock()
            return listOf(FtpEntry("a.bin", false, false, 1L, 0L))
        }
        override fun exists(path: String): Boolean { maybeBlock(); return true }
        override fun mkdir(path: String) {}
        override fun deleteFile(path: String) { maybeBlock() }
        override fun removeDir(path: String) {}
        override fun rename(oldPath: String, newPath: String) {}
        override fun retrieveStream(path: String): InputStream = throw UnsupportedOperationException()
        override fun storeStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()
        override fun completePendingCommand() = true
        override fun abort() { aborted = true; state.aborts.add(this); gate.countDown() }
        override fun close() {}
    }

    private class State {
        val hang = AtomicBoolean(false)
        @Volatile var blockedCalls = CountDownLatch(1)
        val aborts = CopyOnWriteArrayList<Any>()
        val opened = CopyOnWriteArrayList<HangingControl>()
    }

    private class StallSource : VfsProvider {
        override val providerId = "src"
        val entered = CountDownLatch(1)
        private val gate = CountDownLatch(1)
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = object : InputStream(),
            com.wantox86.kangfilex.domain.vfs.AbortableStream {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                entered.countDown(); gate.await(); throw SocketException("closed")
            }
            override fun abort() { gate.countDown() }
        }
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    @Test(timeout = 60000)
    fun cleanupTimeoutAbortsBlockingControlAndFreesProviderForNextOperation() = runBlocking {
        val state = State()
        val config = ServerConfig("kf36", "KF-36", ProtocolType.FTP, "127.0.0.1", 21, username = "u")
        val dest = FtpVfsProvider(config, "pw", connector = { _, _ -> HangingControl(state).also { state.opened.add(it) } })
        val src = StallSource()
        val engine = TransferEngine(
            src, dest, ioDispatcher = Dispatchers.IO,
            cleanupBackoffMs = listOf(10L), cleanupTimeoutMs = 500L
        )
        val file = VfsFile("a.bin", "/s/a.bin", false, 100L, 0L, "src")
        val job = async(Dispatchers.Default) {
            engine.execute(
                TransferRequest("j", TransferOperation.COPY, listOf(file), "/dest", destProviderId = dest.providerId)
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
        }
        assertTrue(src.entered.await(10, TimeUnit.SECONDS))
        state.hang.set(true) // mulai sekarang list/delete di kontrol FTP blocking tanpa batas
        val t0 = System.nanoTime()
        job.cancel()
        try {
            withTimeout(10_000) { job.await() }
            throw AssertionError("Harus dibatalkan")
        } catch (e: CancellationException) {
        }
        val cancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("cancel harus dibatasi cleanupTimeout, ms=$cancelMs", cancelMs < 5000)
        assertEquals("partial tercatat tertinggal", 1, engine.leftoverPartials.size)
        assertTrue("kontrol yang blocking harus di-abort", state.aborts.isNotEmpty())

        // Operasi FTP berikutnya di provider yang sama: tidak boleh tertahan mutex (thread blocking sudah lepas).
        state.hang.set(false)
        val t1 = System.nanoTime()
        val listing = withTimeout(5_000) { dest.listFiles("/") }
        assertTrue(listing.isSuccess)
        assertEquals(1, listing.getOrThrow().size)
        val nextMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)
        assertTrue("operasi berikutnya cepat (reconnect), ms=$nextMs", nextMs < 4000)
        assertTrue("koneksi baru dibuka setelah abort", state.opened.size >= 3)
    }
}
