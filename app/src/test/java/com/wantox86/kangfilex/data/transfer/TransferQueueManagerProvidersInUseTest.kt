package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class TransferQueueManagerProvidersInUseTest {

    @Test
    fun providersInUseTracksActiveAndQueuedJobsAndClearsOnCompletion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerJob = SupervisorJob()
        val managerScope = CoroutineScope(managerJob + dispatcher)

        val job1Started = CompletableDeferred<Unit>()
        val releaseJob1 = CompletableDeferred<Unit>()

        val localProvider = FakeSuspendingVfsProvider("local")
        val srcActive = FakeSuspendingVfsProvider("srv-src-active").apply {
            putFile("/src/a.txt", "isi-aktif".toByteArray())
        }
        val dstActive = FakeSuspendingVfsProvider("srv-dst-active").apply {
            putDir("/dst")
            onBeforeOpenOutput = { path ->
                if (path == "/dst/a.txt") {
                    job1Started.complete(Unit)
                    releaseJob1.await()
                }
            }
        }
        val srcQueued = FakeSuspendingVfsProvider("srv-src-queued").apply {
            putFile("/src/b.txt", "isi-antre".toByteArray())
        }
        val dstQueued = FakeSuspendingVfsProvider("srv-dst-queued").apply {
            putDir("/dst")
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            srcActive.providerId to srcActive,
            dstActive.providerId to dstActive,
            srcQueued.providerId to srcQueued,
            dstQueued.providerId to dstQueued
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )

        try {
            // Awalnya kosong
            assertEquals(emptySet<String>(), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            // Job 1 aktif: sumber + tujuan harus tercatat
            manager.enqueue(
                TransferRequest(
                    jobId = "job-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(srcActive.fileAt("/src/a.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-dst-active"
                )
            )
            advanceUntilIdle()
            assertTrue(job1Started.isCompleted)
            assertEquals(setOf("srv-src-active", "srv-dst-active"), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            // Job 2 antre: sumber + tujuan job antre ikut tercatat
            manager.enqueue(
                TransferRequest(
                    jobId = "job-queued",
                    operation = TransferOperation.COPY,
                    sources = listOf(srcQueued.fileAt("/src/b.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-dst-queued"
                )
            )
            assertEquals(
                setOf("srv-src-active", "srv-dst-active", "srv-src-queued", "srv-dst-queued"),
                manager.providersInUse.value
            )
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            // Lepaskan job 1: kedua job selesai dan flow kembali kosong
            releaseJob1.complete(Unit)
            advanceUntilIdle()
            assertFalse(manager.state.value.isBusy)
            assertEquals(emptySet<String>(), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")
        } finally {
            releaseJob1.complete(Unit)
            managerJob.cancel()
            managerJob.join()
        }
    }

    @Test
    fun providersInUseClearsAfterCancelJobsUsingForActiveAndQueuedJobs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerJob = SupervisorJob()
        val managerScope = CoroutineScope(managerJob + dispatcher)

        val job1Started = CompletableDeferred<Unit>()
        val releaseJob1 = CompletableDeferred<Unit>()

        val localProvider = FakeSuspendingVfsProvider("local")
        val srcProvider = FakeSuspendingVfsProvider("srv-src").apply {
            putFile("/src/one.txt", "satu".toByteArray())
            putFile("/src/two.txt", "dua".toByteArray())
        }
        val targetProvider = FakeSuspendingVfsProvider("srv-target").apply {
            putDir("/dst")
            onBeforeOpenOutput = { path ->
                if (path == "/dst/one.txt") {
                    job1Started.complete(Unit)
                    releaseJob1.await()
                }
            }
        }
        val otherQueuedSrc = FakeSuspendingVfsProvider("srv-other-queued").apply {
            putFile("/src/three.txt", "tiga".toByteArray())
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            srcProvider.providerId to srcProvider,
            targetProvider.providerId to targetProvider,
            otherQueuedSrc.providerId to otherQueuedSrc
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-cancel-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(srcProvider.fileAt("/src/one.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-target"
                )
            )
            advanceUntilIdle()
            assertTrue(job1Started.isCompleted)

            manager.enqueue(
                TransferRequest(
                    jobId = "job-cancel-queued",
                    operation = TransferOperation.COPY,
                    sources = listOf(otherQueuedSrc.fileAt("/src/three.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-target"
                )
            )
            assertEquals(
                setOf("srv-src", "srv-target", "srv-other-queued"),
                manager.providersInUse.value
            )
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            val finished = manager.cancelJobsUsing("srv-target", timeoutMs = 5_000L)
            assertTrue(finished)
            advanceUntilIdle()

            assertFalse(manager.state.value.isBusy)
            assertEquals(emptySet<String>(), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")
        } finally {
            releaseJob1.complete(Unit)
            managerJob.cancel()
            managerJob.join()
        }
    }

    @Test
    fun cancelJobsUsingQueuedOnlyRemovesOnlyCancelledProviderFromFlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerJob = SupervisorJob()
        val managerScope = CoroutineScope(managerJob + dispatcher)

        val activeStarted = CompletableDeferred<Unit>()
        val releaseActive = CompletableDeferred<Unit>()

        val localProvider = FakeSuspendingVfsProvider("local")
        val keepSrc = FakeSuspendingVfsProvider("srv-keep-src").apply {
            putFile("/src/keep.txt", "tetap".toByteArray())
        }
        val keepDst = FakeSuspendingVfsProvider("srv-keep-dst").apply {
            putDir("/dst")
            onBeforeOpenOutput = { path ->
                if (path == "/dst/keep.txt") {
                    activeStarted.complete(Unit)
                    releaseActive.await()
                }
            }
        }
        val dropProvider = FakeSuspendingVfsProvider("srv-drop").apply {
            putFile("/src/drop.txt", "batal".toByteArray())
            putDir("/dst")
        }
        val providers = mapOf(
            localProvider.providerId to localProvider,
            keepSrc.providerId to keepSrc,
            keepDst.providerId to keepDst,
            dropProvider.providerId to dropProvider
        )
        val manager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = managerScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> providers[id] }
        )

        try {
            manager.enqueue(
                TransferRequest(
                    jobId = "job-keep",
                    operation = TransferOperation.COPY,
                    sources = listOf(keepSrc.fileAt("/src/keep.txt")),
                    destDirPath = "/dst",
                    destProviderId = "srv-keep-dst"
                )
            )
            advanceUntilIdle()
            assertTrue(activeStarted.isCompleted)

            // Job antre dengan destProviderId null (fallback ke provider sumber srv-drop)
            manager.enqueue(
                TransferRequest(
                    jobId = "job-drop",
                    operation = TransferOperation.COPY,
                    sources = listOf(dropProvider.fileAt("/src/drop.txt")),
                    destDirPath = "/dst",
                    destProviderId = null
                )
            )
            assertEquals(setOf("srv-keep-src", "srv-keep-dst", "srv-drop"), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            val finished = manager.cancelJobsUsing("srv-drop", timeoutMs = 5_000L)
            assertTrue(finished)
            assertEquals(setOf("srv-keep-src", "srv-keep-dst"), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")

            releaseActive.complete(Unit)
            advanceUntilIdle()
            assertEquals(emptySet<String>(), manager.providersInUse.value)
            assertConsistentWithFlow(manager, providers.keys + "srv-idle")
        } finally {
            releaseActive.complete(Unit)
            managerJob.cancel()
            managerJob.join()
        }
    }

    private fun assertConsistentWithFlow(manager: TransferQueueManager, ids: Set<String>) {
        val flowSet = manager.providersInUse.value
        for (id in ids) {
            assertEquals(
                "isProviderInUse($id) harus konsisten dengan providersInUse=$flowSet",
                id in flowSet,
                manager.isProviderInUse(id)
            )
        }
    }

    private class FakeSuspendingVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = ConcurrentHashMap.newKeySet<String>().apply { add("/") }
        private val files = ConcurrentHashMap<String, ByteArray>()
        private val connected = AtomicBoolean(true)

        var onBeforeOpenOutput: (suspend (path: String) -> Unit)? = null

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
            onBeforeOpenOutput?.invoke(norm)
            if (!overwrite && files.containsKey(norm)) throw FileAlreadyExistsException(norm)
            files[norm] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) {
                    buffer.write(b)
                    files[norm] = buffer.toByteArray()
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    buffer.write(b, off, len)
                    files[norm] = buffer.toByteArray()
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
