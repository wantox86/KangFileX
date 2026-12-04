package com.wantox86.kangfilex.presentation.viewmodel

import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.ServerEntity
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.ui.components.SERVER_DISCONNECT_IN_USE_MESSAGE
import com.wantox86.kangfilex.presentation.ui.components.SERVER_EDIT_IN_USE_MESSAGE
import com.wantox86.kangfilex.presentation.ui.components.SERVER_IN_USE_WARNING
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DualPaneViewModelServerInUseTest {

    private val localVolume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private fun serverConfig(id: String, label: String): ServerConfig = ServerConfig(
        id = id,
        label = label,
        protocol = ProtocolType.SMB,
        host = "192.168.1.10",
        port = 445,
        rootPath = "/",
        username = "budi",
        shareName = "Share"
    )

    @Test
    fun isServerInUseByTransferTrueWhenActiveJobUsesServerAsDestinationAndFalseAfterComplete() = runBlocking {
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = InMemoryFakeVfsProvider("local").apply {
            putDir(localVolume.rootPath)
            putFile("${localVolume.rootPath}/upload.bin", ByteArray(8 * 1024) { 1 })
        }

        val firstChunkWritten = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val chunkCounter = AtomicInteger(0)

        val destConfig = serverConfig("srv-dest", "NAS Tujuan")
        val otherConfig = serverConfig("srv-other", "NAS Lain")
        val destProvider = InMemoryFakeVfsProvider(destConfig.id).apply {
            putDir("/dst")
            onWriteChunk = { path ->
                if (path == "/dst/upload.bin" && chunkCounter.incrementAndGet() == 1) {
                    firstChunkWritten.countDown()
                    allowResume.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val otherProvider = InMemoryFakeVfsProvider(otherConfig.id).apply {
            putDir("/dst")
        }

        val providers = mapOf(
            destConfig.id to destProvider,
            otherConfig.id to otherProvider
        )
        val harness = createHarness(queueScope, localProvider, providers)

        try {
            connectServer(harness, destConfig)
            connectServer(harness, otherConfig)

            assertFalse(harness.viewModel.isServerInUseByTransfer(destConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(otherConfig.id))

            harness.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-dest-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("${localVolume.rootPath}/upload.bin")),
                    destDirPath = "/dst",
                    destProviderId = destConfig.id
                )
            )
            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))

            assertTrue(harness.viewModel.isServerInUseByTransfer(destConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(otherConfig.id))

            allowResume.countDown()
            withTimeout(5_000L) {
                harness.queueManager.state.first { !it.isBusy }
            }

            assertFalse(harness.viewModel.isServerInUseByTransfer(destConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(otherConfig.id))
        } finally {
            allowResume.countDown()
            harness.viewModel.viewModelScope.shutdownAndJoin()
            queueScope.shutdownAndJoin()
            harness.mainDispatcher.close()
        }
    }

    @Test
    fun isServerInUseByTransferTrueWhenActiveJobUsesServerAsSourceAndFalseAfterComplete() = runBlocking {
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val firstChunkWritten = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val chunkCounter = AtomicInteger(0)

        val localProvider = InMemoryFakeVfsProvider("local").apply {
            putDir(localVolume.rootPath)
            putDir("${localVolume.rootPath}/downloads")
            onWriteChunk = { path ->
                if (path == "${localVolume.rootPath}/downloads/remote.bin" && chunkCounter.incrementAndGet() == 1) {
                    firstChunkWritten.countDown()
                    allowResume.await(5, TimeUnit.SECONDS)
                }
            }
        }

        val srcConfig = serverConfig("srv-src", "NAS Sumber")
        val otherConfig = serverConfig("srv-other", "NAS Lain")
        val srcProvider = InMemoryFakeVfsProvider(srcConfig.id).apply {
            putFile("/src/remote.bin", ByteArray(8 * 1024) { 2 })
        }
        val otherProvider = InMemoryFakeVfsProvider(otherConfig.id)

        val providers = mapOf(
            srcConfig.id to srcProvider,
            otherConfig.id to otherProvider
        )
        val harness = createHarness(queueScope, localProvider, providers)

        try {
            connectServer(harness, srcConfig)
            connectServer(harness, otherConfig)

            harness.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-src-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(srcProvider.fileAt("/src/remote.bin")),
                    destDirPath = "${localVolume.rootPath}/downloads",
                    destProviderId = localProvider.providerId
                )
            )
            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))

            assertTrue(harness.viewModel.isServerInUseByTransfer(srcConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(otherConfig.id))

            allowResume.countDown()
            withTimeout(5_000L) {
                harness.queueManager.state.first { !it.isBusy }
            }

            assertFalse(harness.viewModel.isServerInUseByTransfer(srcConfig.id))
        } finally {
            allowResume.countDown()
            harness.viewModel.viewModelScope.shutdownAndJoin()
            queueScope.shutdownAndJoin()
            harness.mainDispatcher.close()
        }
    }

    @Test
    fun isServerInUseByTransferTrueForQueuedJobAndFalseForIdleServer() = runBlocking {
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = InMemoryFakeVfsProvider("local").apply {
            putDir(localVolume.rootPath)
            putFile("${localVolume.rootPath}/a.bin", ByteArray(8 * 1024) { 4 })
            putFile("${localVolume.rootPath}/b.bin", ByteArray(4 * 1024) { 5 })
        }

        val firstChunkWritten = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val chunkCounter = AtomicInteger(0)

        val activeConfig = serverConfig("srv-active", "NAS Aktif")
        val queuedConfig = serverConfig("srv-queued", "NAS Antre")
        val idleConfig = serverConfig("srv-idle", "NAS Nganggur")

        val activeProvider = InMemoryFakeVfsProvider(activeConfig.id).apply {
            putDir("/dst")
            onWriteChunk = { path ->
                if (path == "/dst/a.bin" && chunkCounter.incrementAndGet() == 1) {
                    firstChunkWritten.countDown()
                    allowResume.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val queuedProvider = InMemoryFakeVfsProvider(queuedConfig.id).apply {
            putDir("/dst")
        }
        val idleProvider = InMemoryFakeVfsProvider(idleConfig.id).apply {
            putDir("/dst")
        }

        val providers = mapOf(
            activeConfig.id to activeProvider,
            queuedConfig.id to queuedProvider,
            idleConfig.id to idleProvider
        )
        val harness = createHarness(queueScope, localProvider, providers)

        try {
            connectServer(harness, activeConfig)
            connectServer(harness, queuedConfig)
            connectServer(harness, idleConfig)

            harness.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-1-active",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("${localVolume.rootPath}/a.bin")),
                    destDirPath = "/dst",
                    destProviderId = activeConfig.id
                )
            )
            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))

            harness.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-2-queued",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("${localVolume.rootPath}/b.bin")),
                    destDirPath = "/dst",
                    destProviderId = queuedConfig.id
                )
            )
            withTimeout(5_000L) {
                harness.queueManager.state.first { it.queuedCount == 1 }
            }

            assertTrue(harness.viewModel.isServerInUseByTransfer(activeConfig.id))
            assertTrue(harness.viewModel.isServerInUseByTransfer(queuedConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(idleConfig.id))

            allowResume.countDown()
            withTimeout(5_000L) {
                harness.queueManager.state.first { !it.isBusy }
            }

            assertFalse(harness.viewModel.isServerInUseByTransfer(activeConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(queuedConfig.id))
            assertFalse(harness.viewModel.isServerInUseByTransfer(idleConfig.id))
        } finally {
            allowResume.countDown()
            harness.viewModel.viewModelScope.shutdownAndJoin()
            queueScope.shutdownAndJoin()
            harness.mainDispatcher.close()
        }
    }

    @Test
    fun serverInUseWarningConstantsContainExpectedMessages() {
        assertEquals(
            "Server ini sedang dipakai transfer; transfer akan dibatalkan.",
            SERVER_IN_USE_WARNING
        )
        assertTrue(SERVER_DISCONNECT_IN_USE_MESSAGE.contains("sedang dipakai transfer"))
        assertTrue(SERVER_EDIT_IN_USE_MESSAGE.contains("sedang dipakai transfer"))
        assertEquals(
            "Server ini sedang dipakai transfer; transfer akan dibatalkan. Lanjut putuskan?",
            SERVER_DISCONNECT_IN_USE_MESSAGE
        )
        assertEquals(
            "Server ini sedang dipakai transfer; menyimpan perubahan akan membatalkan transfer. Lanjut edit?",
            SERVER_EDIT_IN_USE_MESSAGE
        )
    }

    private suspend fun CoroutineScope.shutdownAndJoin() {
        coroutineContext[Job]!!.cancelAndJoin()
    }

    private data class TestHarness(
        val registry: VfsProviderRegistry,
        val queueManager: TransferQueueManager,
        val viewModel: DualPaneViewModel,
        val mainDispatcher: ExecutorCoroutineDispatcher
    )

    private fun createHarness(
        queueScope: CoroutineScope,
        localProvider: InMemoryFakeVfsProvider,
        remoteProviders: Map<String, InMemoryFakeVfsProvider>
    ): TestHarness {
        val dao = InMemoryServerDao()
        val vault = InMemoryCredentialVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val factory = VfsProviderFactory { config, _ ->
            remoteProviders[config.id]
                ?: error("Provider fake tidak terdaftar untuk ${config.id}")
        }
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = Dispatchers.IO,
            engineBufferSize = 1024,
            providerResolver = { id -> registry.findProvider(id) }
        )
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "vm-main-test").apply { isDaemon = true }
        }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val viewModel = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            mainDispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            providerRegistry = registry,
            serverRepository = repository,
            providerFactory = factory
        )
        return TestHarness(registry, queueManager, viewModel, mainDispatcher)
    }

    private suspend fun connectServer(harness: TestHarness, config: ServerConfig) {
        harness.viewModel.saveServer(config, "pwd-uji")
        withTimeout(5_000L) {
            harness.viewModel.uiState.first { state -> state.servers.any { it.config.id == config.id } }
        }
        harness.viewModel.onServerConnect(config.id)
        withTimeout(5_000L) {
            harness.registry.connectedServerIds.first { config.id in it }
        }
    }

    private class InMemoryServerDao : ServerDao {
        private val rows = ConcurrentHashMap<String, ServerEntity>()
        private val flow = MutableStateFlow<List<ServerEntity>>(emptyList())

        private fun sortedSnapshot(): List<ServerEntity> =
            rows.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

        override fun observeAll(): Flow<List<ServerEntity>> = flow
        override suspend fun getAll(): List<ServerEntity> = sortedSnapshot()
        override suspend fun getById(id: String): ServerEntity? = rows[id]
        override suspend fun upsert(entity: ServerEntity) {
            rows[entity.id] = entity
            flow.value = sortedSnapshot()
        }

        override suspend fun deleteById(id: String) {
            rows.remove(id)
            flow.value = sortedSnapshot()
        }
    }

    private class InMemoryCredentialVault : CredentialVault {
        private val secrets = ConcurrentHashMap<String, String>()
        override fun putSecret(serverId: String, secret: String) {
            secrets[serverId] = secret
        }

        override fun getSecret(serverId: String): String? = secrets[serverId]
        override fun deleteSecret(serverId: String) {
            secrets.remove(serverId)
        }
    }

    private class InMemoryFakeVfsProvider(
        override val providerId: String
    ) : VfsProvider {

        private val directories = ConcurrentHashMap.newKeySet<String>().apply { add("/") }
        private val files = ConcurrentHashMap<String, ByteArray>()
        private val connected = AtomicBoolean(providerId == "local")

        var onWriteChunk: ((path: String) -> Unit)? = null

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
