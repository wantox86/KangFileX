package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TransferQueueManagerDisconnectTest {

    @Test
    fun cancelJobsUsingCancelsActiveJobAndRunsCleanupDeleteBeforeDisconnect() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = FakeDisconnectVfsProvider("local").apply {
            putFile("/src/slow.bin", ByteArray(64 * 1024) { 7 })
        }
        val firstChunkWritten = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val chunkCounter = AtomicInteger(0)

        val remoteProvider = FakeDisconnectVfsProvider("srv-nas").apply {
            putDir("/dst")
            onWriteChunk = { path ->
                if (path == "/dst/slow.bin") {
                    val count = chunkCounter.incrementAndGet()
                    if (count == 1) {
                        firstChunkWritten.countDown()
                        allowResume.await(5, TimeUnit.SECONDS)
                    } else {
                        Thread.sleep(20)
                    }
                }
            }
            onDelete = {
                // Simulasi latensi jaringan delete agar urutan benar-benar teruji menunggu join().
                Thread.sleep(80)
                events.add("delete")
            }
            onDisconnect = {
                events.add("disconnect")
            }
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            remoteProvider.providerId to remoteProvider
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = Dispatchers.IO,
            engineBufferSize = 1024,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-active-disconnect",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("/src/slow.bin")),
                    destDirPath = "/dst",
                    destProviderId = "srv-nas"
                )
            )

            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
            assertTrue(remoteProvider.exists("/dst/slow.bin"))
            assertTrue(manager.isProviderInUse("srv-nas"))

            val disconnectJob = launch(Dispatchers.Default) {
                val finished = manager.cancelJobsUsing("srv-nas", timeoutMs = 5_000L)
                assertTrue(finished)
                remoteProvider.disconnect()
            }
            delay(50)
            allowResume.countDown()
            disconnectJob.join()

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Cancelled)
            val cancelled = outcome as TransferOutcome.Cancelled
            assertEquals("job-active-disconnect", cancelled.jobId)
            assertTrue(cancelled.leftoverPartials.isEmpty())

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertFalse(manager.isProviderInUse("srv-nas"))
            assertFalse(remoteProvider.exists("/dst/slow.bin"))

            val deleteIdx = events.indexOf("delete")
            val disconnectIdx = events.indexOf("disconnect")
            assertTrue("Event delete harus tercatat: $events", deleteIdx >= 0)
            assertTrue("Event disconnect harus tercatat: $events", disconnectIdx >= 0)
            assertTrue("Cleanup delete harus terjadi sebelum disconnect: $events", deleteIdx < disconnectIdx)
        } finally {
            allowResume.countDown()
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun cancelJobsUsingRemovesQueuedJobsForTargetProviderAndPreservesOtherProviders() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = FakeDisconnectVfsProvider("local").apply {
            putFile("/src/other1.bin", ByteArray(4 * 1024) { 1 })
            putFile("/src/other2.txt", "tetap-jalan".toByteArray())
            putFile("/src/to_nas.txt", "ke-nas".toByteArray())
            putDir("/local_dst")
        }
        val otherStarted = CountDownLatch(1)
        val releaseOther = CountDownLatch(1)
        val otherChunk = AtomicInteger(0)
        val otherProvider = FakeDisconnectVfsProvider("srv-other").apply {
            putDir("/dst")
            onWriteChunk = { path ->
                if (path == "/dst/other1.bin" && otherChunk.incrementAndGet() == 1) {
                    otherStarted.countDown()
                    releaseOther.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val nasProvider = FakeDisconnectVfsProvider("srv-nas").apply {
            putDir("/dst")
            putFile("/src/from_nas.txt", "dari-nas".toByteArray())
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            otherProvider.providerId to otherProvider,
            nasProvider.providerId to nasProvider
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = Dispatchers.IO,
            engineBufferSize = 1024,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            assertFalse(manager.isProviderInUse("srv-other"))
            assertFalse(manager.isProviderInUse("srv-nas"))
            assertFalse(manager.isProviderInUse("srv-idle"))

            // Job 1 aktif memakai srv-other
            manager.enqueue(
                TransferRequest(
                    jobId = "job-other-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("/src/other1.bin")),
                    destDirPath = "/dst",
                    destProviderId = "srv-other"
                )
            )
            assertTrue(otherStarted.await(5, TimeUnit.SECONDS))

            // Job 2 & 3 antre memakai srv-nas (sebagai tujuan & sebagai sumber)
            manager.enqueue(
                TransferRequest(
                    jobId = "job-nas-queued-dst",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("/src/to_nas.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-nas"
                )
            )
            manager.enqueue(
                TransferRequest(
                    jobId = "job-nas-queued-src",
                    operation = TransferOperation.COPY,
                    sources = listOf(nasProvider.fileAt("/src/from_nas.txt")),
                    destDirPath = "/local_dst",
                    destProviderId = "local"
                )
            )
            // Job 4 antre memakai srv-other
            manager.enqueue(
                TransferRequest(
                    jobId = "job-other-queued",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("/src/other2.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-other"
                )
            )

            assertTrue(manager.isProviderInUse("srv-other"))
            assertTrue(manager.isProviderInUse("srv-nas"))
            assertFalse(manager.isProviderInUse("srv-idle"))
            assertEquals(3, manager.state.value.queuedCount)

            val finished = manager.cancelJobsUsing("srv-nas", timeoutMs = 5_000L)
            assertTrue(finished)
            assertFalse(manager.isProviderInUse("srv-nas"))
            assertTrue(manager.isProviderInUse("srv-other"))
            assertEquals(1, manager.state.value.queuedCount)

            val fail1 = withTimeout(5_000L) { outcomes.receive() }
            val fail2 = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(fail1 is TransferOutcome.Failed)
            assertTrue(fail2 is TransferOutcome.Failed)
            assertEquals("job-nas-queued-dst", fail1.jobId)
            assertEquals("job-nas-queued-src", fail2.jobId)
            assertEquals(
                "Transfer dibatalkan: server dilepas/diputus sebelum transfer dimulai",
                (fail1 as TransferOutcome.Failed).message
            )
            assertEquals(
                "Transfer dibatalkan: server dilepas/diputus sebelum transfer dimulai",
                (fail2 as TransferOutcome.Failed).message
            )

            // Lepaskan job srv-other: keduanya harus tetap sukses
            releaseOther.countDown()
            val ok1 = withTimeout(5_000L) { outcomes.receive() }
            val ok2 = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(ok1 is TransferOutcome.Completed)
            assertEquals("job-other-active", ok1.jobId)
            assertTrue(ok2 is TransferOutcome.Completed)
            assertEquals("job-other-queued", ok2.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertFalse(manager.isProviderInUse("srv-other"))
            assertFalse(nasProvider.exists("/dst/to_nas.txt"))
            assertTrue(otherProvider.exists("/dst/other2.txt"))
        } finally {
            releaseOther.countDown()
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun cancelJobsUsingReportsLeftoverPartialsWhenCleanupDeleteAlwaysFails() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = FakeDisconnectVfsProvider("local").apply {
            putFile("/src/stuck.bin", ByteArray(8 * 1024) { 9 })
        }
        val remoteProvider = FakeDisconnectVfsProvider("srv-nas").apply {
            putDir("/dst")
            alwaysFailDelete = true
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            remoteProvider.providerId to remoteProvider
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = Dispatchers.IO,
            engineBufferSize = 1024,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        var cancelTriggered = false
        val cancelResultRef = java.util.concurrent.atomic.AtomicBoolean(false)
        var chunks = 0
        remoteProvider.onWriteChunk = { path ->
            if (path == "/dst/stuck.bin") {
                chunks++
                if (chunks == 2 && !cancelTriggered) {
                    cancelTriggered = true
                    managerScope.launch {
                        cancelResultRef.set(manager.cancelJobsUsing("srv-nas", timeoutMs = 15_000L))
                    }
                }
                // Beri waktu job pembatalan berjalan sebelum chunk berikutnya ditulis.
                if (chunks >= 2) Thread.sleep(50)
            }
        }

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-leftover-cancel",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("/src/stuck.bin")),
                    destDirPath = "/dst",
                    destProviderId = "srv-nas"
                )
            )

            val outcome = withTimeout(20_000L) { outcomes.receive() }
            assertTrue("outcome=$outcome", outcome is TransferOutcome.Cancelled)
            val cancelled = outcome as TransferOutcome.Cancelled
            assertEquals("job-leftover-cancel", cancelled.jobId)
            assertTrue(
                "leftoverPartials harus berisi nama file, got ${cancelled.leftoverPartials}",
                cancelled.leftoverPartials.any { it.contains("stuck.bin") }
            )

            withTimeout(20_000L) { manager.state.first { !it.isBusy } }
            assertTrue(cancelResultRef.get())
            assertTrue(remoteProvider.exists("/dst/stuck.bin"))
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    private suspend fun CoroutineScope.shutdownAndJoin() {
        coroutineContext[Job]!!.cancelAndJoin()
    }

    private fun collectOutcomes(
        scope: CoroutineScope,
        manager: TransferQueueManager
    ): Channel<TransferOutcome> {
        val channel = Channel<TransferOutcome>(Channel.UNLIMITED)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            manager.outcomes.collect { channel.send(it) }
        }
        return channel
    }

    private class FakeDisconnectVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = ConcurrentHashMap.newKeySet<String>().apply { add("/") }
        private val files = ConcurrentHashMap<String, ByteArray>()
        private val connected = AtomicBoolean(true)

        var onWriteChunk: ((path: String) -> Unit)? = null
        var onDelete: ((path: String) -> Unit)? = null
        var onDisconnect: (() -> Unit)? = null
        var alwaysFailDelete: Boolean = false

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

        override suspend fun connect(): Result<Unit> {
            connected.set(true)
            return Result.success(Unit)
        }

        override suspend fun disconnect() {
            connected.set(false)
            onDisconnect?.invoke()
        }

        override suspend fun isConnected(): Boolean = connected.get()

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
            if (!overwrite && files.containsKey(norm)) throw FileAlreadyExistsException(norm)
            files[norm] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) {
                    buffer.write(b)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    buffer.write(b, off, len)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm)
                }

                override fun close() {
                    files[norm] = buffer.toByteArray()
                }
            }
        }

        override suspend fun createDirectory(path: String): Result<Unit> = runCatching {
            putDir(path)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            val norm = normalize(path)
            onDelete?.invoke(norm)
            if (alwaysFailDelete) {
                return Result.failure(IOException("Gagal menghapus file parsial"))
            }
            return if (files.remove(norm) != null) {
                Result.success(Unit)
            } else {
                Result.failure(FileNotFoundException("Tidak ditemukan: $norm"))
            }
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())

        override suspend fun exists(path: String): Boolean {
            val norm = normalize(path)
            return norm == "/" || files.containsKey(norm) || directories.contains(norm)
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
