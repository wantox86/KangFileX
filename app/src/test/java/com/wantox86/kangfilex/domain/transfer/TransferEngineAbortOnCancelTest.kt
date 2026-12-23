package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.AbortableStream
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * KF-36: Cancel saat read soket menggantung harus langsung berefek lewat [AbortableStream],
 * bukan menunggu read selesai.
 */
class TransferEngineAbortOnCancelTest {

    private class StallingSource(private val gate: CountDownLatch, val aborts: AtomicInteger) : VfsProvider {
        override val providerId = "src"
        val entered = CountDownLatch(1)
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = object : InputStream(), AbortableStream {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                entered.countDown()
                // Meniru read soket tanpa timeout: hanya lepas bila di-abort.
                gate.await()
                throw SocketException("Socket closed")
            }
            override fun abort() { aborts.incrementAndGet(); gate.countDown() }
        }
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    private class SinkDest(private val hangDelete: Boolean = false) : VfsProvider {
        override val providerId = "dst"
        val deletes = AtomicInteger()
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = throw UnsupportedOperationException()
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = object : OutputStream() {
            override fun write(b: Int) {}
        }
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            deletes.incrementAndGet()
            if (hangDelete) kotlinx.coroutines.delay(Long.MAX_VALUE) // server mati: delete menggantung
            return Result.success(Unit)
        }
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = path == "/dest"
    }

    @Test(timeout = 30000)
    fun cancelReleasesBlockedReadAndEndsAsCancellation() = runBlocking {
        val gate = CountDownLatch(1)
        val aborts = AtomicInteger()
        val src = StallingSource(gate, aborts)
        val dst = SinkDest()
        val engine = TransferEngine(src, dst, ioDispatcher = Dispatchers.IO, cleanupBackoffMs = listOf(10L))
        val file = VfsFile("a.bin", "/s/a.bin", false, 100L, 0L, "src")
        val job = async(Dispatchers.Default) {
            engine.execute(
                TransferRequest("j", TransferOperation.COPY, listOf(file), "/dest")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
        }
        assertTrue("read harus sudah menggantung", src.entered.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        job.cancel()
        try {
            withTimeout(10_000) { job.await() }
            throw AssertionError("Harus dibatalkan")
        } catch (e: CancellationException) {
            // diharapkan
        }
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("cancel harus cepat, ms=$ms", ms < 5000)
        assertEquals("stream di-abort tepat sekali", 1, aborts.get())
        assertTrue("file parsial dibersihkan", dst.deletes.get() >= 1)
    }

    @Test(timeout = 30000)
    fun nonAbortableStreamStillWorksAndNormalTransferDoesNotAbort() = runBlocking {
        val aborts = AtomicInteger()
        val src = object : VfsProvider by StallingSource(CountDownLatch(0), aborts) {
            override suspend fun openInputStream(path: String): InputStream =
                java.io.ByteArrayInputStream(ByteArray(1000))
        }
        val dst = SinkDest()
        val engine = TransferEngine(src, dst, ioDispatcher = Dispatchers.IO)
        val file = VfsFile("a.bin", "/s/a.bin", false, 1000L, 0L, "src")
        val result = engine.execute(
            TransferRequest("j", TransferOperation.COPY, listOf(file), "/dest")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals(1000L, result.bytesTransferred)
        assertEquals(0, aborts.get())
        assertTrue(result.errors.isEmpty())
    }

    @Test(timeout = 30000)
    fun cancelFinishesQuicklyWhenPartialCleanupHangsAndRecordsLeftover() = runBlocking {
        val gate = CountDownLatch(1)
        val src = StallingSource(gate, AtomicInteger())
        val dst = SinkDest(hangDelete = true)
        val engine = TransferEngine(
            src, dst, ioDispatcher = Dispatchers.IO,
            cleanupBackoffMs = listOf(10L), cleanupTimeoutMs = 500L
        )
        val file = VfsFile("a.bin", "/s/a.bin", false, 100L, 0L, "src")
        val job = async(Dispatchers.Default) {
            engine.execute(
                TransferRequest("j", TransferOperation.COPY, listOf(file), "/dest")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
        }
        assertTrue(src.entered.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        job.cancel()
        try {
            withTimeout(10_000) { job.await() }
            throw AssertionError("Harus dibatalkan")
        } catch (e: CancellationException) {
        }
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("cancel harus selesai dalam batas cleanup, ms=$ms", ms < 5000)
        assertEquals(1, engine.leftoverPartials.size)
        assertTrue(engine.leftoverPartials[0].contains("/dest/a.bin"))
    }

    /** KF-38: close() upload yang menggantung (kuras TLS) masih bisa dibatalkan. */
    @Test(timeout = 30000)
    fun cancelWhileOutputCloseHangsStillAborts() = runBlocking {
        val closing = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val src = object : VfsProvider by StallingSource(CountDownLatch(0), AtomicInteger()) {
            override suspend fun openInputStream(path: String): InputStream = java.io.ByteArrayInputStream(ByteArray(10))
        }
        val dst = object : VfsProvider by SinkDest() {
            override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream =
                object : OutputStream(), AbortableStream {
                    override fun write(b: Int) {}
                    override fun close() {
                        closing.countDown()
                        gate.await()
                        throw IOException("diputus")
                    }
                    override fun abort() { gate.countDown() }
                }
        }
        val engine = TransferEngine(src, dst, ioDispatcher = Dispatchers.IO, cleanupBackoffMs = listOf(10L))
        val file = VfsFile("a.bin", "/s/a.bin", false, 10L, 0L, "src")
        val job = async(Dispatchers.Default) {
            engine.execute(TransferRequest("j", TransferOperation.COPY, listOf(file), "/dest")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
        }
        assertTrue(closing.await(10, TimeUnit.SECONDS))
        job.cancel()
        try {
            withTimeout(5_000) { job.await() }
            throw AssertionError("Harus dibatalkan")
        } catch (e: CancellationException) {
        }
    }
}
