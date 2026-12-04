package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.atomic.AtomicInteger

class TransferEngineCleanupTest {

    @Test
    fun cleanupRetriesTwiceThenSucceedsOnWriteFailureAndLeavesNoLeftover() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/video.bin", ByteArray(8 * 1024) { 1 })
        dest.putDir("/dst")

        var writeChunks = 0
        dest.failOnWrite = { path ->
            if (path == "/dst/video.bin") {
                writeChunks++
                if (writeChunks == 2) IOException("Koneksi putus di tengah tulis") else null
            } else {
                null
            }
        }
        // Delete gagal 2 kali (simulasi STATUS_SHARING_VIOLATION), sukses pada percobaan ke-3.
        dest.deleteHandler = { path, attempt ->
            if (attempt <= 2) {
                Result.failure(IOException("STATUS_SHARING_VIOLATION percobaan #$attempt"))
            } else {
                dest.removeEntry(path)
            }
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-retry-write-fail",
                operation = TransferOperation.COPY,
                sources = listOf(source.fileAt("/src/video.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(0, result.filesTransferred)
        assertEquals(3, dest.deleteAttemptCount)
        assertFalse(dest.exists("/dst/video.bin"))
        assertTrue(engine.leftoverPartials.isEmpty())
        assertTrue(result.errors.none { it.contains("File parsial tertinggal") })
    }

    @Test
    fun cleanupRetriesTwiceThenSucceedsOnCancelAndLeavesNoLeftover() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/cancel_ok.bin", ByteArray(16 * 1024) { 2 })
        dest.putDir("/dst")

        var transferJob: Job? = null
        var writes = 0
        dest.onWriteChunk = { path ->
            if (path == "/dst/cancel_ok.bin") {
                writes++
                if (writes == 2) {
                    transferJob?.cancel()
                }
            }
        }
        dest.deleteHandler = { path, attempt ->
            if (attempt <= 2) {
                Result.failure(IOException("Handle masih terkunci #$attempt"))
            } else {
                dest.removeEntry(path)
            }
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        var caughtCancellation = false
        transferJob = launch(dispatcher) {
            try {
                engine.execute(
                    request = TransferRequest(
                        jobId = "job-retry-cancel",
                        operation = TransferOperation.COPY,
                        sources = listOf(source.fileAt("/src/cancel_ok.bin")),
                        destDirPath = "/dst",
                        destProviderId = dest.providerId
                    ),
                    onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
                )
            } catch (ce: CancellationException) {
                caughtCancellation = true
                throw ce
            }
        }

        transferJob.join()

        assertTrue(caughtCancellation)
        assertTrue(transferJob.isCancelled)
        assertEquals(3, dest.deleteAttemptCount)
        assertFalse(dest.exists("/dst/cancel_ok.bin"))
        assertTrue(engine.leftoverPartials.isEmpty())
    }

    @Test
    fun cleanupAlwaysFailingRecordsLeftoverAndErrorOnWriteFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/stuck.bin", ByteArray(8 * 1024) { 3 })
        dest.putDir("/dst")

        var writes = 0
        dest.failOnWrite = { path ->
            if (path == "/dst/stuck.bin") {
                writes++
                if (writes == 2) IOException("Gagal tulis di tengah") else null
            } else {
                null
            }
        }
        dest.deleteHandler = { _, _ ->
            Result.failure(IOException("Tidak bisa menghapus file parsial"))
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-always-fail-write",
                operation = TransferOperation.COPY,
                sources = listOf(source.fileAt("/src/stuck.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(4, dest.deleteAttemptCount)
        assertTrue(dest.exists("/dst/stuck.bin"))
        assertEquals(1, engine.leftoverPartials.size)
        assertTrue(engine.leftoverPartials.first().contains("stuck.bin"))
        assertTrue(
            "Expected leftover error message, got ${result.errors}",
            result.errors.any { it == "File parsial tertinggal di tujuan: stuck.bin" }
        )
    }

    @Test
    fun cleanupAlwaysFailingOnCancelRecordsLeftoverAndRethrowsCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/stuck_cancel.bin", ByteArray(16 * 1024) { 4 })
        dest.putDir("/dst")

        var transferJob: Job? = null
        var writes = 0
        dest.onWriteChunk = { path ->
            if (path == "/dst/stuck_cancel.bin") {
                writes++
                if (writes == 2) {
                    transferJob?.cancel()
                }
            }
        }
        dest.deleteHandler = { _, _ ->
            Result.failure(IOException("Provider sudah ditutup"))
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        var caughtCancellation = false
        transferJob = launch(dispatcher) {
            try {
                engine.execute(
                    request = TransferRequest(
                        jobId = "job-always-fail-cancel",
                        operation = TransferOperation.COPY,
                        sources = listOf(source.fileAt("/src/stuck_cancel.bin")),
                        destDirPath = "/dst",
                        destProviderId = dest.providerId
                    ),
                    onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
                )
            } catch (ce: CancellationException) {
                caughtCancellation = true
                throw ce
            }
        }

        transferJob.join()

        assertTrue(caughtCancellation)
        assertTrue(transferJob.isCancelled)
        assertEquals(4, dest.deleteAttemptCount)
        assertEquals(1, engine.leftoverPartials.size)
        assertTrue(engine.leftoverPartials.first().contains("stuck_cancel.bin"))
    }

    @Test
    fun cleanupTreatsFileNotFoundExceptionAsSuccessWithoutExtraRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/already_gone.bin", ByteArray(8 * 1024) { 5 })
        dest.putDir("/dst")

        var writes = 0
        dest.failOnWrite = { path ->
            if (path == "/dst/already_gone.bin") {
                writes++
                if (writes == 2) IOException("Gagal tulis") else null
            } else {
                null
            }
        }
        // Bungkus FileNotFoundException di dalam cause chain untuk menguji pemeriksaan cause.
        dest.deleteHandler = { _, _ ->
            Result.failure(IOException("Wrapper delete gagal", FileNotFoundException("Sudah tidak ada")))
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-fnf",
                operation = TransferOperation.COPY,
                sources = listOf(source.fileAt("/src/already_gone.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, dest.deleteAttemptCount)
        assertTrue(engine.leftoverPartials.isEmpty())
        assertTrue(result.errors.none { it.contains("File parsial tertinggal") })
    }

    @Test
    fun cleanupDeletesDestinationWhenCloseThrowsIncompleteUploadIOException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/terpotong.bin", ByteArray(4 * 1024) { 6 })
        dest.putDir("/dst")

        dest.failOnClose = { path ->
            if (path == "/dst/terpotong.bin") {
                IOException("Upload tidak lengkap: server menerima 1024 dari 4096 byte")
            } else {
                null
            }
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-close-incomplete",
                operation = TransferOperation.COPY,
                sources = listOf(source.fileAt("/src/terpotong.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertTrue("delete harus terpanggil pada IOException mismatch ukuran", dest.deleteAttemptCount >= 1)
        assertFalse(dest.exists("/dst/terpotong.bin"))
        assertEquals(0, result.filesTransferred)
        assertEquals(0L, result.bytesTransferred)
        assertTrue("result.errors harus mencatat kegagalan upload", result.errors.isNotEmpty())
        assertTrue(result.errors.any { it.contains("Upload tidak lengkap") })
        assertTrue(engine.leftoverPartials.isEmpty())
    }

    @Test
    fun cleanupDoesNotDeleteDestinationWhenCloseThrowsUploadUnverifiedException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/tak-terverifikasi.bin", ByteArray(4 * 1024) { 7 })
        dest.putDir("/dst")

        dest.failOnClose = { path ->
            if (path == "/dst/tak-terverifikasi.bin") {
                UploadUnverifiedException(
                    "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual."
                )
            } else {
                null
            }
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-close-unverified-copy",
                operation = TransferOperation.COPY,
                sources = listOf(source.fileAt("/src/tak-terverifikasi.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(0, dest.deleteAttemptCount)
        assertTrue("File tujuan harus tetap ada saat UploadUnverifiedException", dest.exists("/dst/tak-terverifikasi.bin"))
        assertEquals(0, result.filesTransferred)
        assertEquals(0L, result.bytesTransferred)
        assertTrue(engine.leftoverPartials.isEmpty())
        assertTrue(
            "Error harus memuat 'tidak dapat diverifikasi', tetapi mendapat: ${result.errors}",
            result.errors.any { it.contains("tidak dapat diverifikasi") }
        )
        assertTrue(
            "Error harus memuat 'Periksa server secara manual', tetapi mendapat: ${result.errors}",
            result.errors.any { it.contains("Periksa server secara manual") }
        )
    }

    @Test
    fun moveDoesNotDeleteSourceOrDestinationWhenCloseThrowsUploadUnverifiedException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = CleanupFakeVfsProvider("src")
        val dest = CleanupFakeVfsProvider("dst")
        source.putFile("/src/move-unverified.bin", ByteArray(4 * 1024) { 8 })
        dest.putDir("/dst")

        dest.failOnClose = { path ->
            if (path == "/dst/move-unverified.bin") {
                UploadUnverifiedException(
                    "Upload tidak dapat diverifikasi: file tidak ditemukan di server setelah diunggah. Periksa server secara manual."
                )
            } else {
                null
            }
        }

        val engine = TransferEngine(
            sourceProvider = source,
            destProvider = dest,
            bufferSize = 1024,
            ioDispatcher = dispatcher,
            cleanupBackoffMs = listOf(0L, 0L, 0L)
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-close-unverified-move",
                operation = TransferOperation.MOVE,
                sources = listOf(source.fileAt("/src/move-unverified.bin")),
                destDirPath = "/dst",
                destProviderId = dest.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(0, dest.deleteAttemptCount)
        assertEquals(0, source.deleteAttemptCount)
        assertTrue("File tujuan harus tetap ada pada MOVE saat UploadUnverifiedException", dest.exists("/dst/move-unverified.bin"))
        assertTrue("File sumber TIDAK boleh dihapus pada MOVE saat UploadUnverifiedException", source.exists("/src/move-unverified.bin"))
        assertEquals(0, result.filesTransferred)
        assertEquals(0L, result.bytesTransferred)
        assertTrue(engine.leftoverPartials.isEmpty())
        assertTrue(result.errors.any { it.contains("tidak dapat diverifikasi") })
        assertTrue(result.errors.any { it.contains("Periksa server secara manual") })
    }

    private class CleanupFakeVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = linkedSetOf("/")
        private val files = linkedMapOf<String, ByteArray>()
        private val deleteAttempts = AtomicInteger(0)

        val deleteAttemptCount: Int
            get() = deleteAttempts.get()

        var onWriteChunk: ((path: String) -> Unit)? = null
        var failOnWrite: ((path: String) -> IOException?)? = null
        var failOnClose: ((path: String) -> IOException?)? = null
        var deleteHandler: ((path: String, attempt: Int) -> Result<Unit>)? = null

        fun putDir(path: String) {
            val norm = normalize(path)
            if (norm == "/") return
            var current = ""
            for (seg in norm.trim('/').split('/')) {
                current += "/$seg"
                directories.add(current)
            }
        }

        fun putFile(path: String, bytes: ByteArray) {
            val norm = normalize(path)
            val parent = parentOf(norm)
            if (parent.isNotEmpty()) putDir(parent)
            files[norm] = bytes.copyOf()
        }

        fun fileAt(path: String): VfsFile {
            val norm = normalize(path)
            val data = files[norm] ?: throw FileNotFoundException("File tidak ditemukan: $norm")
            return VfsFile(
                name = nameOf(norm),
                path = norm,
                isDirectory = false,
                size = data.size.toLong(),
                lastModified = 1_700_000_000_000L,
                providerId = providerId
            )
        }

        fun removeEntry(path: String): Result<Unit> {
            val norm = normalize(path)
            return if (files.remove(norm) != null) {
                Result.success(Unit)
            } else {
                Result.failure(FileNotFoundException("Tidak ditemukan: $norm"))
            }
        }

        override suspend fun connect(): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected(): Boolean = true

        override suspend fun listFiles(path: String): Result<List<VfsFile>> = runCatching {
            val norm = normalize(path)
            if (norm !in directories) throw FileNotFoundException("Folder tidak ditemukan: $norm")
            val prefix = if (norm == "/") "/" else "$norm/"
            files.entries
                .filter { it.key.startsWith(prefix) && !it.key.removePrefix(prefix).contains('/') }
                .map { (filePath, bytes) ->
                    VfsFile(
                        name = nameOf(filePath),
                        path = filePath,
                        isDirectory = false,
                        size = bytes.size.toLong(),
                        lastModified = 1_700_000_000_000L,
                        providerId = providerId
                    )
                }
        }

        override suspend fun openInputStream(path: String): InputStream {
            val norm = normalize(path)
            val data = files[norm] ?: throw FileNotFoundException("File tidak ditemukan: $norm")
            return ByteArrayInputStream(data)
        }

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            val norm = normalize(path)
            if (!overwrite && norm in files) throw FileAlreadyExistsException(norm)
            files[norm] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) {
                    failOnWrite?.invoke(norm)?.let { throw it }
                    buffer.write(b)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    failOnWrite?.invoke(norm)?.let { throw it }
                    buffer.write(b, off, len)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm)
                }

                override fun close() {
                    files[norm] = buffer.toByteArray()
                    failOnClose?.invoke(norm)?.let { throw it }
                }
            }
        }

        override suspend fun createDirectory(path: String): Result<Unit> = runCatching {
            putDir(path)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            val attempt = deleteAttempts.incrementAndGet()
            val handler = deleteHandler
            if (handler != null) {
                return handler(normalize(path), attempt)
            }
            return removeEntry(path)
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())

        override suspend fun exists(path: String): Boolean {
            val norm = normalize(path)
            return norm == "/" || norm in files || norm in directories
        }

        private fun normalize(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "/") return "/"
            val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            val collapsed = withLeading.replace(Regex("/+"), "/").trimEnd('/')
            return if (collapsed.isEmpty()) "/" else collapsed
        }

        private fun parentOf(norm: String): String {
            if (norm == "/") return ""
            val idx = norm.lastIndexOf('/')
            return if (idx <= 0) "/" else norm.substring(0, idx)
        }

        private fun nameOf(norm: String): String {
            if (norm == "/") return ""
            val idx = norm.lastIndexOf('/')
            return if (idx >= 0) norm.substring(idx + 1) else norm
        }
    }
}
