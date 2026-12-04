package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.data.smb.SmbSessionConnector
import com.wantox86.kangfilex.data.smb.SmbVfsProvider
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CrossProviderQueueManagerTest {

    @Test
    fun crossProviderRequestRoutesSourceAndDestViaResolver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local")
        val providerA = FakeVfsProvider("srv-a").apply {
            putFile("/src/copy.txt", "salin-a-ke-b".toByteArray())
            putFile("/src/move.txt", "pindah-a-ke-b".toByteArray())
        }
        val providerB = FakeVfsProvider("srv-b").apply {
            putDir("/dst")
        }
        val providers = mapOf(
            providerA.providerId to providerA,
            providerB.providerId to providerB
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-copy-ab",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/copy.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )
            manager.enqueue(
                TransferRequest(
                    jobId = "job-move-ab",
                    operation = TransferOperation.MOVE,
                    sources = listOf(providerA.fileAt("/src/move.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )

            val copyOutcome = withTimeout(5_000L) { outcomes.receive() }
            val moveOutcome = withTimeout(5_000L) { outcomes.receive() }

            assertTrue(copyOutcome is TransferOutcome.Completed)
            assertEquals("job-copy-ab", copyOutcome.jobId)
            assertTrue(moveOutcome is TransferOutcome.Completed)
            assertEquals("job-move-ab", moveOutcome.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }

            assertArrayEquals("salin-a-ke-b".toByteArray(), providerB.readBytes("/dst/copy.txt"))
            assertTrue(providerA.exists("/src/copy.txt"))

            assertArrayEquals("pindah-a-ke-b".toByteArray(), providerB.readBytes("/dst/move.txt"))
            assertFalse(providerA.exists("/src/move.txt"))

            // Provider default tidak tersentuh
            assertFalse(defaultProvider.exists("/dst/copy.txt"))
            assertFalse(defaultProvider.exists("/dst/move.txt"))
            assertEquals(0, providerA.openStreamCount)
            assertEquals(0, providerB.openStreamCount)
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun nullDestProviderIdUsesSourceProvider() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local")
        val providerA = FakeVfsProvider("srv-a").apply {
            putFile("/src/item.txt", "sama-provider".toByteArray())
            putDir("/dst")
        }
        val providerB = FakeVfsProvider("srv-b").apply {
            putDir("/dst")
        }
        val providers = mapOf(
            providerA.providerId to providerA,
            providerB.providerId to providerB
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-same-dest-null",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/item.txt")),
                    destDirPath = "/dst",
                    destProviderId = null
                )
            )

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Completed)
            assertEquals("job-same-dest-null", outcome.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }

            assertArrayEquals("sama-provider".toByteArray(), providerA.readBytes("/dst/item.txt"))
            assertFalse(providerB.exists("/dst/item.txt"))
            assertFalse(defaultProvider.exists("/dst/item.txt"))
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun unknownSourceOrDestProviderEmitsFailedWithoutCrashingQueue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local")
        val providerA = FakeVfsProvider("srv-a").apply {
            putFile("/src/ok.txt", "valid".toByteArray())
        }
        val providerB = FakeVfsProvider("srv-b").apply {
            putDir("/dst")
        }
        val providers = mapOf(
            providerA.providerId to providerA,
            providerB.providerId to providerB
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            val unknownSourceFile = VfsFile(
                name = "ghost.txt",
                path = "/ghost.txt",
                isDirectory = false,
                size = 4L,
                lastModified = 1_700_000_000_000L,
                providerId = "srv-unknown-src"
            )

            manager.enqueue(
                TransferRequest(
                    jobId = "job-unknown-src",
                    operation = TransferOperation.COPY,
                    sources = listOf(unknownSourceFile),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )
            manager.enqueue(
                TransferRequest(
                    jobId = "job-unknown-dst",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/ok.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-unknown-dst"
                )
            )
            // Job valid setelah dua job gagal tetap berjalan normal
            manager.enqueue(
                TransferRequest(
                    jobId = "job-valid-after-fail",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/ok.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )

            val srcFail = withTimeout(5_000L) { outcomes.receive() }
            val dstFail = withTimeout(5_000L) { outcomes.receive() }
            val validDone = withTimeout(5_000L) { outcomes.receive() }

            assertTrue(srcFail is TransferOutcome.Failed)
            assertEquals("job-unknown-src", srcFail.jobId)
            val srcMsg = (srcFail as TransferOutcome.Failed).message
            assertEquals("Server sumber tidak terhubung", srcMsg)
            assertFalse(srcMsg.contains("pw-uji"))

            assertTrue(dstFail is TransferOutcome.Failed)
            assertEquals("job-unknown-dst", dstFail.jobId)
            val dstMsg = (dstFail as TransferOutcome.Failed).message
            assertEquals("Server tujuan tidak terhubung", dstMsg)
            assertFalse(dstMsg.contains("pw-uji"))

            assertTrue(validDone is TransferOutcome.Completed)
            assertEquals("job-valid-after-fail", validDone.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertArrayEquals("valid".toByteArray(), providerB.readBytes("/dst/ok.txt"))
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun mixedSourceProvidersInSingleRequestEmitsFailed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local")
        val providerA = FakeVfsProvider("srv-a").apply {
            putFile("/a.txt", "isi-a".toByteArray())
        }
        val providerB = FakeVfsProvider("srv-b").apply {
            putFile("/b.txt", "isi-b".toByteArray())
            putDir("/dst")
        }
        val providers = mapOf(
            providerA.providerId to providerA,
            providerB.providerId to providerB
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-mixed",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/a.txt"), providerB.fileAt("/b.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Failed)
            assertEquals("job-mixed", outcome.jobId)
            val msg = (outcome as TransferOutcome.Failed).message
            assertEquals("Sumber transfer harus berasal dari satu provider", msg)
            assertFalse(msg.contains("pw-uji"))

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertFalse(providerB.exists("/dst/a.txt"))
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun nullResolverUsesDefaultVfsProviderForRegression() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local").apply {
            putFile("/src/legacy.txt", "regresi-phase-2".toByteArray())
            putDir("/dst")
        }
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = null
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            val sourceWithDifferentId = defaultProvider.fileAt("/src/legacy.txt").copy(providerId = "srv-any")
            manager.enqueue(
                TransferRequest(
                    jobId = "job-legacy",
                    operation = TransferOperation.COPY,
                    sources = listOf(sourceWithDifferentId),
                    destDirPath = "/dst",
                    destProviderId = "srv-other"
                )
            )

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Completed)
            assertEquals("job-legacy", outcome.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertArrayEquals("regresi-phase-2".toByteArray(), defaultProvider.readBytes("/dst/legacy.txt"))
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun cancelActiveCancelsOnlyActiveCrossProviderJobAndNextJobCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val defaultProvider = FakeVfsProvider("local")
        val providerA = FakeVfsProvider("srv-a").apply {
            putFile("/src/slow.bin", ByteArray(8 * 1024) { 7 })
            putFile("/src/next.txt", "tetap-jalan".toByteArray())
        }
        val providerB = FakeVfsProvider("srv-b").apply {
            putDir("/dst")
        }
        val providers = mapOf(
            providerA.providerId to providerA,
            providerB.providerId to providerB
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            engineBufferSize = 1024,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        var slowChunksWritten = 0
        providerB.onWriteChunk = { path ->
            if (path == "/dst/slow.bin") {
                slowChunksWritten++
                if (slowChunksWritten == 2) {
                    manager.cancelActive()
                }
            }
        }

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-cross-cancel",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/slow.bin")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )
            manager.enqueue(
                TransferRequest(
                    jobId = "job-cross-next",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.fileAt("/src/next.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-b"
                )
            )

            val firstOutcome = withTimeout(5_000L) { outcomes.receive() }
            val secondOutcome = withTimeout(5_000L) { outcomes.receive() }

            assertTrue(firstOutcome is TransferOutcome.Cancelled)
            assertEquals("job-cross-cancel", firstOutcome.jobId)

            assertTrue(secondOutcome is TransferOutcome.Completed)
            assertEquals("job-cross-next", secondOutcome.jobId)

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
            assertFalse(providerB.exists("/dst/slow.bin"))
            assertTrue(providerA.exists("/src/slow.bin"))
            assertArrayEquals("tetap-jalan".toByteArray(), providerB.readBytes("/dst/next.txt"))
            assertEquals(0, providerA.openStreamCount)
            assertEquals(0, providerB.openStreamCount)
        } finally {
            managerScope.shutdownAndJoin()
        }
    }

    @Test
    fun failedOutcomeFromProviderAuthErrorDoesNotLeakSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val dummySecret = "pw-uji"
        val defaultProvider = FakeVfsProvider("local")
        val destProvider = FakeVfsProvider("srv-dest").apply { putDir("/dst") }
        val failingSmb = SmbVfsProvider(
            config = ServerConfig(
                id = "srv-smb-fail",
                label = "SMB Gagal",
                protocol = ProtocolType.SMB,
                host = "192.168.1.99",
                port = 445,
                rootPath = "/",
                username = "tester",
                authType = AuthType.PASSWORD,
                shareName = "Data"
            ),
            secret = dummySecret,
            connector = SmbSessionConnector { _, _ ->
                throw RuntimeException("Koneksi ditolak untuk rahasia $dummySecret")
            },
            ioDispatcher = dispatcher
        )
        val providers = mapOf<String, VfsProvider>(
            failingSmb.providerId to failingSmb,
            destProvider.providerId to destProvider
        )
        val manager = TransferQueueManager(
            vfsProvider = defaultProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )
        val outcomes = collectOutcomes(managerScope, manager)

        try {
            val remoteDir = VfsFile(
                name = "folder",
                path = "/folder",
                isDirectory = true,
                size = 0L,
                lastModified = 1_700_000_000_000L,
                providerId = failingSmb.providerId
            )
            manager.enqueue(
                TransferRequest(
                    jobId = "job-secret-check",
                    operation = TransferOperation.COPY,
                    sources = listOf(remoteDir),
                    destDirPath = "/dst",
                    destProviderId = destProvider.providerId
                )
            )

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Failed)
            assertEquals("job-secret-check", outcome.jobId)
            val message = (outcome as TransferOutcome.Failed).message
            assertTrue(message.isNotBlank())
            assertFalse(message.contains(dummySecret))

            withTimeout(5_000L) { manager.state.first { !it.isBusy } }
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

    private class FakeVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = linkedSetOf("/")
        private val files = linkedMapOf<String, ByteArray>()
        private val openStreams = AtomicInteger(0)

        val openStreamCount: Int
            get() = openStreams.get()

        var onWriteChunk: ((path: String) -> Unit)? = null

        private var connected = true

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

        fun readBytes(path: String): ByteArray {
            val norm = normalize(path)
            return files[norm]?.copyOf() ?: throw FileNotFoundException("File tidak ditemukan: $norm")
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
            connected = true
            return Result.success(Unit)
        }

        override suspend fun disconnect() {
            connected = false
        }

        override suspend fun isConnected(): Boolean = connected

        override suspend fun listFiles(path: String): Result<List<VfsFile>> = runCatching {
            val norm = normalize(path)
            if (norm !in directories) throw FileNotFoundException("Folder tidak ditemukan: $norm")
            val prefix = if (norm == "/") "/" else "$norm/"
            val result = mutableListOf<VfsFile>()

            for (dir in directories) {
                if (dir == "/" || dir == norm) continue
                if (dir.startsWith(prefix)) {
                    val rem = dir.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(
                            VfsFile(
                                name = rem,
                                path = dir,
                                isDirectory = true,
                                size = 0L,
                                lastModified = 1_700_000_000_000L,
                                providerId = providerId
                            )
                        )
                    }
                }
            }
            for ((filePath, bytes) in files) {
                if (filePath.startsWith(prefix)) {
                    val rem = filePath.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(
                            VfsFile(
                                name = rem,
                                path = filePath,
                                isDirectory = false,
                                size = bytes.size.toLong(),
                                lastModified = 1_700_000_000_000L,
                                providerId = providerId
                            )
                        )
                    }
                }
            }
            result
        }

        override suspend fun openInputStream(path: String): InputStream {
            val norm = normalize(path)
            val data = files[norm] ?: throw FileNotFoundException("File tidak ditemukan: $norm")
            openStreams.incrementAndGet()
            val delegate = ByteArrayInputStream(data)
            val closed = AtomicBoolean(false)
            return object : InputStream() {
                override fun read(): Int = delegate.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
                override fun close() {
                    if (closed.compareAndSet(false, true)) {
                        openStreams.decrementAndGet()
                        delegate.close()
                    }
                }
            }
        }

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            val norm = normalize(path)
            if (norm in directories) throw IOException("Target adalah folder: $norm")
            if (!overwrite && norm in files) throw FileAlreadyExistsException(norm)
            openStreams.incrementAndGet()
            files[norm] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            val closed = AtomicBoolean(false)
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
                    if (closed.compareAndSet(false, true)) {
                        try {
                            files[norm] = buffer.toByteArray()
                        } finally {
                            openStreams.decrementAndGet()
                        }
                    }
                }
            }
        }

        override suspend fun createDirectory(path: String): Result<Unit> = runCatching {
            val norm = normalize(path)
            if (norm == "/") return@runCatching
            if (norm in files) throw IOException("File sudah ada pada path: $norm")
            putDir(norm)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = runCatching {
            val norm = normalize(path)
            if (norm == "/") throw IllegalArgumentException("Root tidak dapat dihapus")
            if (files.remove(norm) != null) return@runCatching
            if (norm in directories) {
                val prefix = "$norm/"
                val childDirs = directories.filter { it.startsWith(prefix) }
                val childFiles = files.keys.filter { it.startsWith(prefix) }
                if (!recursive && (childDirs.isNotEmpty() || childFiles.isNotEmpty())) {
                    throw IOException("Folder tidak kosong: $norm")
                }
                childDirs.forEach { directories.remove(it) }
                childFiles.forEach { files.remove(it) }
                directories.remove(norm)
                return@runCatching
            }
            throw FileNotFoundException("Tidak ditemukan: $norm")
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = runCatching {
            val oldNorm = normalize(oldPath)
            val newNorm = normalize(newPath)
            if (newNorm in files || newNorm in directories) throw FileAlreadyExistsException(newNorm)
            val data = files.remove(oldNorm)
            if (data != null) {
                files[newNorm] = data
                return@runCatching
            }
            throw FileNotFoundException("Sumber tidak ditemukan: $oldNorm")
        }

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
