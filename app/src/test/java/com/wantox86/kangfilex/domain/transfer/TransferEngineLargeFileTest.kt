package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.IdentityHashMap

/**
 * KF-31: transfer >2 GiB / >4 GiB sepenuhnya Long, progres benar, memori konstan (satu buffer tetap).
 * Tanpa file nyata: sumber mengalirkan N byte sintetis, tujuan hanya menghitung.
 */
class TransferEngineLargeFileTest {

    private val GiB = 1024L * 1024L * 1024L

    private class SyntheticSource(private val size: Long) : VfsProvider {
        override val providerId = "src"
        val buffersSeen = IdentityHashMap<ByteArray, Boolean>()
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = object : InputStream() {
            private var remaining = size
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                buffersSeen[b] = true
                if (remaining <= 0L) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    private class CountingDest : VfsProvider {
        override val providerId = "dst"
        var written = 0L
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = throw UnsupportedOperationException()
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = object : OutputStream() {
            override fun write(b: Int) { written++ }
            override fun write(b: ByteArray, off: Int, len: Int) { written += len }
        }
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = path == "/dest"
    }

    private fun run(size: Long, expectMultipleFiles: Boolean = false) = kotlinx.coroutines.test.runTest {
        val src = SyntheticSource(size)
        val dst = CountingDest()
        val progress = mutableListOf<TransferProgress>()
        var now = 0L
        val engine = TransferEngine(src, dst, ioDispatcher = StandardTestDispatcher(testScheduler), nowMillis = { now += 150; now })
        val big = VfsFile("big.bin", "/s/big.bin", false, size, 0L, "src")
        val result = engine.execute(
            TransferRequest("j", TransferOperation.COPY, listOf(big), "/dest"),
            onProgress = { progress += it }
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(size, result.bytesTransferred)
        assertEquals(size, dst.written)
        assertEquals(1, result.filesTransferred)
        assertTrue(result.errors.isEmpty())
        // memori konstan: tepat SATU buffer dipakai untuk seluruh stream
        assertEquals("satu buffer tetap", 1, src.buffersSeen.size)
        assertEquals(size, progress.last().totalBytes)
        assertEquals(size, progress.last().bytesTransferred)
        // progres monoton & tak pernah negatif / meluap
        var prev = -1L
        for (p in progress) {
            assertTrue("bytes tidak boleh negatif/turun: ${p.bytesTransferred}", p.bytesTransferred >= prev)
            assertTrue(p.bytesTransferred <= p.totalBytes)
            prev = p.bytesTransferred
            assertTrue(ProgressMath.percent(p.bytesTransferred, p.totalBytes) in 0..100)
        }
        assertEquals(100, ProgressMath.percent(progress.last().bytesTransferred, progress.last().totalBytes))
        assertTrue("kecepatan tak negatif", progress.all { it.speedBytesPerSec >= 0L })
    }

    @Test fun copy2GiBPlusOneByte() = run(2 * GiB + 1)
    @Test fun copyJustBelow2GiB() = run(2 * GiB - 1)
    @Test fun copy4GiBPlus() = run(4 * GiB + 12345)
    @Test fun copy6GiB() = run(6 * GiB)
}
