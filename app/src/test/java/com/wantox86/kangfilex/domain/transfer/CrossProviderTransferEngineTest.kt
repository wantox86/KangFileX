package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
import kotlin.random.Random

class CrossProviderTransferEngineTest {

    @Test
    fun copyFileAndNestedFolderAcrossProvidersPreservesContentAndStructure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val singleBytes = "Halo lintas provider A ke B".toByteArray()
        providerA.putFile("/single.txt", singleBytes)

        val file1Bytes = Random(11).nextBytes(2048)
        val file2Bytes = Random(22).nextBytes(4096)
        providerA.putDir("/project")
        providerA.putFile("/project/readme.bin", file1Bytes)
        providerA.putDir("/project/sub/deep")
        providerA.putFile("/project/sub/deep/data.bin", file2Bytes)
        providerA.putDir("/project/empty")

        val engine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            bufferSize = 1024,
            ioDispatcher = dispatcher
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-cross-copy",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/single.txt"), providerA.dirAt("/project")),
                destDirPath = "/backup",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        val expectedBytes = singleBytes.size.toLong() + file1Bytes.size.toLong() + file2Bytes.size.toLong()
        assertEquals(3, result.filesTransferred)
        assertEquals(0, result.filesSkipped)
        assertEquals(expectedBytes, result.bytesTransferred)
        assertTrue(result.errors.isEmpty())

        // Isi byte & struktur lengkap di tujuan B
        assertArrayEquals(singleBytes, providerB.readBytes("/backup/single.txt"))
        assertArrayEquals(file1Bytes, providerB.readBytes("/backup/project/readme.bin"))
        assertArrayEquals(file2Bytes, providerB.readBytes("/backup/project/sub/deep/data.bin"))
        assertTrue(providerB.exists("/backup/project/empty"))
        assertTrue(providerB.isDirectory("/backup/project/empty"))

        // Sumber A tetap utuh
        assertTrue(providerA.exists("/single.txt"))
        assertArrayEquals(singleBytes, providerA.readBytes("/single.txt"))
        assertTrue(providerA.exists("/project/sub/deep/data.bin"))
        assertTrue(providerA.exists("/project/empty"))

        // Tidak ada handle stream yang bocor
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    @Test
    fun moveAcrossProvidersSkipsRenameVerifiesAndDeletesSourceWhileSameProviderUsesRename() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val crossPayload = Random(33).nextBytes(6000)
        providerA.putFile("/src/cross.bin", crossPayload)

        val crossEngine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            bufferSize = 1024,
            ioDispatcher = dispatcher
        )

        val crossResult = crossEngine.execute(
            request = TransferRequest(
                jobId = "job-cross-move",
                operation = TransferOperation.MOVE,
                sources = listOf(providerA.fileAt("/src/cross.bin")),
                destDirPath = "/dst",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, crossResult.filesTransferred)
        assertEquals(crossPayload.size.toLong(), crossResult.bytesTransferred)
        assertTrue(crossResult.errors.isEmpty())
        // Lintas provider TIDAK memakai fast-path rename
        assertEquals(0, providerA.renameCount)
        assertEquals(0, providerB.renameCount)
        assertEquals(1, providerA.openInputCount)
        assertEquals(1, providerB.openOutputCount)
        assertArrayEquals(crossPayload, providerB.readBytes("/dst/cross.bin"))
        assertFalse(providerA.exists("/src/cross.bin"))
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)

        // MOVE pada provider yang sama tetap memakai fast-path rename
        val samePayload = "pindah-lokal".toByteArray()
        providerA.putFile("/same/old.txt", samePayload)
        providerA.putDir("/same_dst")
        val inputsBefore = providerA.openInputCount
        val outputsBefore = providerA.openOutputCount

        val sameEngine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerA,
            ioDispatcher = dispatcher
        )

        val sameResult = sameEngine.execute(
            request = TransferRequest(
                jobId = "job-same-move",
                operation = TransferOperation.MOVE,
                sources = listOf(providerA.fileAt("/same/old.txt")),
                destDirPath = "/same_dst"
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, sameResult.filesTransferred)
        assertEquals(samePayload.size.toLong(), sameResult.bytesTransferred)
        assertTrue(sameResult.errors.isEmpty())
        assertEquals(1, providerA.renameCount)
        assertEquals(inputsBefore, providerA.openInputCount)
        assertEquals(outputsBefore, providerA.openOutputCount)
        assertFalse(providerA.exists("/same/old.txt"))
        assertArrayEquals(samePayload, providerA.readBytes("/same_dst/old.txt"))
    }

    @Test
    fun selfCopyGuardChecksProviderIdAndPath() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val payload = "isi-folder-a".toByteArray()
        providerA.putFile("/a/doc.txt", payload)

        // 1. Provider SAMA: /a -> /a/b harus ditolak
        val sameEngine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerA,
            ioDispatcher = dispatcher
        )
        try {
            sameEngine.execute(
                request = TransferRequest(
                    jobId = "job-same-self",
                    operation = TransferOperation.COPY,
                    sources = listOf(providerA.dirAt("/a")),
                    destDirPath = "/a/b"
                ),
                onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
            )
            fail("Expected TransferException for /a -> /a/b on same provider")
        } catch (_: TransferException) {
            // expected
        }
        assertFalse(providerA.exists("/a/b"))

        // 2. Provider BEDA: providerA:/a -> providerB:/a/b DIIZINKAN
        val crossEngine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            ioDispatcher = dispatcher
        )
        val crossResult = crossEngine.execute(
            request = TransferRequest(
                jobId = "job-cross-same-path",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.dirAt("/a")),
                destDirPath = "/a/b",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, crossResult.filesTransferred)
        assertEquals(payload.size.toLong(), crossResult.bytesTransferred)
        assertTrue(crossResult.errors.isEmpty())
        assertArrayEquals(payload, providerB.readBytes("/a/b/a/doc.txt"))
        assertTrue(providerA.exists("/a/doc.txt"))
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    @Test
    fun crossProviderConflictsCheckedOnDestinationForOverwriteSkipAutoRenameAndApplyToAll() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val engine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            ioDispatcher = dispatcher
        )

        // Pastikan konflik dicek di TUJUAN B, bukan sumber A:
        // A punya /out/only_on_a.txt, B tidak punya -> tidak ada konflik
        providerA.putFile("/src/only_on_a.txt", "tanpa-konflik".toByteArray())
        providerA.putFile("/out/only_on_a.txt", "ada-di-sumber-saja".toByteArray())
        var unexpectedConflict = false
        val noConflictResult = engine.execute(
            request = TransferRequest(
                jobId = "job-no-conflict",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/src/only_on_a.txt")),
                destDirPath = "/out",
                destProviderId = providerB.providerId
            ),
            onConflict = {
                unexpectedConflict = true
                ConflictDecision(ConflictAction.OVERWRITE)
            }
        )
        assertFalse(unexpectedConflict)
        assertEquals(1, noConflictResult.filesTransferred)
        assertArrayEquals("tanpa-konflik".toByteArray(), providerB.readBytes("/out/only_on_a.txt"))

        // 1. OVERWRITE
        providerA.putFile("/src/over.txt", "BARU".toByteArray())
        providerB.putFile("/out/over.txt", "LAMA".toByteArray())
        var capturedInfo: ConflictInfo? = null
        val overwriteResult = engine.execute(
            request = TransferRequest(
                jobId = "job-overwrite",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/src/over.txt")),
                destDirPath = "/out",
                destProviderId = providerB.providerId
            ),
            onConflict = { info ->
                capturedInfo = info
                ConflictDecision(ConflictAction.OVERWRITE)
            }
        )
        assertNotNull(capturedInfo)
        assertEquals(providerB.providerId, capturedInfo?.existingDest?.providerId)
        assertEquals(1, overwriteResult.filesTransferred)
        assertArrayEquals("BARU".toByteArray(), providerB.readBytes("/out/over.txt"))

        // 2. SKIP pada MOVE: tujuan tetap, sumber tidak terhapus
        providerA.putFile("/src/skip.txt", "SUMBER-SKIP".toByteArray())
        providerB.putFile("/out/skip.txt", "TUJUAN-SKIP".toByteArray())
        val skipResult = engine.execute(
            request = TransferRequest(
                jobId = "job-skip-move",
                operation = TransferOperation.MOVE,
                sources = listOf(providerA.fileAt("/src/skip.txt")),
                destDirPath = "/out",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.SKIP) }
        )
        assertEquals(0, skipResult.filesTransferred)
        assertEquals(1, skipResult.filesSkipped)
        assertTrue(providerA.exists("/src/skip.txt"))
        assertArrayEquals("SUMBER-SKIP".toByteArray(), providerA.readBytes("/src/skip.txt"))
        assertArrayEquals("TUJUAN-SKIP".toByteArray(), providerB.readBytes("/out/skip.txt"))

        // 3. AUTO_RENAME -> file (1).txt
        providerA.putFile("/src/file.txt", "ISI-BARU".toByteArray())
        providerB.putFile("/out/file.txt", "ISI-LAMA".toByteArray())
        val renameResult = engine.execute(
            request = TransferRequest(
                jobId = "job-autorename",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/src/file.txt")),
                destDirPath = "/out",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.AUTO_RENAME) }
        )
        assertEquals(1, renameResult.filesTransferred)
        assertArrayEquals("ISI-LAMA".toByteArray(), providerB.readBytes("/out/file.txt"))
        assertArrayEquals("ISI-BARU".toByteArray(), providerB.readBytes("/out/file (1).txt"))

        // 4. applyToAll = true -> callback hanya dipanggil sekali
        val names = listOf("m1.txt", "m2.txt", "m3.txt")
        names.forEach { n ->
            providerA.putFile("/batch/$n", "NEW-$n".toByteArray())
            providerB.putFile("/batch_out/$n", "OLD-$n".toByteArray())
        }
        var promptCount = 0
        val applyAllResult = engine.execute(
            request = TransferRequest(
                jobId = "job-apply-all",
                operation = TransferOperation.COPY,
                sources = names.map { providerA.fileAt("/batch/$it") },
                destDirPath = "/batch_out",
                destProviderId = providerB.providerId
            ),
            onConflict = {
                promptCount++
                ConflictDecision(ConflictAction.OVERWRITE, applyToAll = true)
            }
        )
        assertEquals(1, promptCount)
        assertEquals(3, applyAllResult.filesTransferred)
        names.forEach { n ->
            assertArrayEquals("NEW-$n".toByteArray(), providerB.readBytes("/batch_out/$n"))
        }
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    @Test
    fun cancelMidStreamDeletesPartialDestFileAndLeaksNoHandles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val payload = Random(55).nextBytes(32 * 1024)
        providerA.putFile("/src/large.bin", payload)

        var transferJob: Job? = null
        var writeCount = 0
        providerB.onWriteChunk = { path, _ ->
            if (path == "/dst/large.bin") {
                writeCount++
                if (writeCount == 2) {
                    transferJob?.cancel()
                }
            }
        }

        val engine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )

        var caughtCancellation = false
        transferJob = launch(dispatcher) {
            try {
                engine.execute(
                    request = TransferRequest(
                        jobId = "job-cancel-mid",
                        operation = TransferOperation.COPY,
                        sources = listOf(providerA.fileAt("/src/large.bin")),
                        destDirPath = "/dst",
                        destProviderId = providerB.providerId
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
        assertTrue(writeCount >= 2)
        // File parsial di tujuan dihapus, sumber tetap ada
        assertFalse(providerB.exists("/dst/large.bin"))
        assertTrue(providerA.exists("/src/large.bin"))
        // Counter handle terbuka harus 0 di kedua provider
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    @Test
    fun pureStreamingInterleavesReadsAndWritesAcrossManyBuffers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val sizeBytes = 100 * 1024 // 100 KB, 25 buffer @ 4096
        val payload = Random(77).nextBytes(sizeBytes)
        providerA.putFile("/stream/video.bin", payload)

        val events = mutableListOf<String>()
        providerA.onReadChunk = { _, bytesRead ->
            if (bytesRead == -1) events.add("EOF") else events.add("R")
        }
        providerB.onWriteChunk = { _, _ ->
            events.add("W")
        }

        val engine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-stream",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/stream/video.bin")),
                destDirPath = "/out",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, result.filesTransferred)
        assertEquals(sizeBytes.toLong(), result.bytesTransferred)
        assertTrue(result.errors.isEmpty())
        assertArrayEquals(payload, providerB.readBytes("/out/video.bin"))

        val eofIndex = events.indexOf("EOF")
        assertTrue("Expected EOF event", eofIndex > 0)
        val writesBeforeEof = events.subList(0, eofIndex).count { it == "W" }
        assertTrue(
            "Expected destination to receive >1 chunk before source reached EOF, got $writesBeforeEof",
            writesBeforeEof > 1
        )
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    @Test
    fun unicodeAndSpaceFileNameTransfersAcrossProviders() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val providerA = InMemoryVfsProvider("prov-a")
        val providerB = InMemoryVfsProvider("prov-b")

        val unicodeName = "Foto Liburan é 日本.txt"
        val payload = "Kenangan liburan 2026 日本語".toByteArray(Charsets.UTF_8)
        providerA.putFile("/album/$unicodeName", payload)

        val engine = TransferEngine(
            sourceProvider = providerA,
            destProvider = providerB,
            ioDispatcher = dispatcher
        )

        val result = engine.execute(
            request = TransferRequest(
                jobId = "job-unicode",
                operation = TransferOperation.COPY,
                sources = listOf(providerA.fileAt("/album/$unicodeName")),
                destDirPath = "/tujuan spasi",
                destProviderId = providerB.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, result.filesTransferred)
        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertTrue(result.errors.isEmpty())
        assertTrue(providerB.exists("/tujuan spasi/$unicodeName"))
        assertArrayEquals(payload, providerB.readBytes("/tujuan spasi/$unicodeName"))
        val listed = providerB.listFiles("/tujuan spasi").getOrThrow()
        assertEquals(listOf(unicodeName), listed.map { it.name })
        assertEquals(0, providerA.openStreamCount)
        assertEquals(0, providerB.openStreamCount)
    }

    private class InMemoryVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = linkedSetOf("/")
        private val files = linkedMapOf<String, ByteArray>()
        private val openStreams = AtomicInteger(0)

        var renameCount: Int = 0
            private set
        var openInputCount: Int = 0
            private set
        var openOutputCount: Int = 0
            private set
        val openStreamCount: Int
            get() = openStreams.get()

        var onReadChunk: ((path: String, bytesRead: Int) -> Unit)? = null
        var onWriteChunk: ((path: String, bytesWritten: Int) -> Unit)? = null
        var failOnRead: ((path: String) -> IOException?)? = null
        var failOnWrite: ((path: String) -> IOException?)? = null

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

        fun isDirectory(path: String): Boolean = normalize(path) in directories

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

        fun dirAt(path: String): VfsFile {
            val norm = normalize(path)
            if (norm !in directories) throw FileNotFoundException("Folder tidak ditemukan: $norm")
            return VfsFile(
                name = nameOf(norm),
                path = norm,
                isDirectory = true,
                size = 0L,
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
            openInputCount++
            openStreams.incrementAndGet()
            val delegate = ByteArrayInputStream(data)
            val closed = AtomicBoolean(false)
            return object : InputStream() {
                override fun read(): Int {
                    failOnRead?.invoke(norm)?.let { throw it }
                    val b = delegate.read()
                    onReadChunk?.invoke(norm, if (b == -1) -1 else 1)
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    failOnRead?.invoke(norm)?.let { throw it }
                    val n = delegate.read(b, off, len)
                    onReadChunk?.invoke(norm, n)
                    return n
                }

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
            val parent = parentOf(norm)
            if (parent.isNotEmpty() && parent !in directories) {
                throw FileNotFoundException("Folder induk tidak ditemukan: $parent")
            }
            openOutputCount++
            openStreams.incrementAndGet()
            files[norm] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            val closed = AtomicBoolean(false)
            return object : OutputStream() {
                override fun write(b: Int) {
                    failOnWrite?.invoke(norm)?.let { throw it }
                    buffer.write(b)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm, 1)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    failOnWrite?.invoke(norm)?.let { throw it }
                    buffer.write(b, off, len)
                    files[norm] = buffer.toByteArray()
                    onWriteChunk?.invoke(norm, len)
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
            renameCount++
            val oldNorm = normalize(oldPath)
            val newNorm = normalize(newPath)
            if (newNorm in files || newNorm in directories) {
                throw FileAlreadyExistsException(newNorm)
            }
            val data = files.remove(oldNorm)
            if (data != null) {
                files[newNorm] = data
                return@runCatching
            }
            if (oldNorm in directories) {
                val prefix = "$oldNorm/"
                val movedDirs = directories.filter { it == oldNorm || it.startsWith(prefix) }
                val movedFiles = files.entries.filter { it.key.startsWith(prefix) }.map { it.key to it.value }
                movedDirs.forEach { directories.remove(it) }
                movedFiles.forEach { files.remove(it.first) }
                movedDirs.forEach { dir ->
                    directories.add(if (dir == oldNorm) newNorm else "$newNorm/${dir.removePrefix(prefix)}")
                }
                movedFiles.forEach { (k, v) ->
                    files["$newNorm/${k.removePrefix(prefix)}"] = v
                }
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
