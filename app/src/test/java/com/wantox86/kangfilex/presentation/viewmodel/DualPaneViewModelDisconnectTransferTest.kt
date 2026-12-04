package com.wantox86.kangfilex.presentation.viewmodel

import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.ServerEntity
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.transfer.TransferOutcome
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
import com.wantox86.kangfilex.presentation.model.ServerConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DualPaneViewModelDisconnectTransferTest {

    private val localVolume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private val smbConfig = ServerConfig(
        id = "srv-nas",
        label = "NAS Kantor",
        protocol = ProtocolType.SMB,
        host = "192.168.1.5",
        port = 445,
        rootPath = "/",
        username = "budi",
        shareName = "Share"
    )

    @Test
    fun onServerDisconnectCancelsActiveTransferAndCleansPartialBeforeDisconnect() = runBlocking {
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localProvider = InMemoryFakeVfsProvider("local").apply {
            putDir(localVolume.rootPath)
            putFile("${localVolume.rootPath}/upload.bin", ByteArray(64 * 1024) { 3 })
        }

        val firstChunkWritten = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val chunkCounter = AtomicInteger(0)
        val events = CopyOnWriteArrayList<String>()

        val remoteProvider = InMemoryFakeVfsProvider(smbConfig.id).apply {
            putDir("/dst")
            onWriteChunk = { path ->
                if (path == "/dst/upload.bin") {
                    if (chunkCounter.incrementAndGet() == 1) {
                        firstChunkWritten.countDown()
                        allowResume.await(5, TimeUnit.SECONDS)
                    } else {
                        Thread.sleep(20)
                    }
                }
            }
            onDelete = {
                Thread.sleep(80)
                events.add("delete")
            }
            onDisconnect = {
                events.add("disconnect")
            }
        }

        val dao = InMemoryServerDao()
        val vault = InMemoryCredentialVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val factory = VfsProviderFactory { _, _ -> remoteProvider }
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

        val outcomes = Channel<TransferOutcome>(Channel.UNLIMITED)
        val outcomeJob = queueScope.launch(start = CoroutineStart.UNDISPATCHED) {
            queueManager.outcomes.collect { outcomes.send(it) }
        }

        try {
            viewModel.saveServer(smbConfig, "pwd-uji")
            withTimeout(5_000L) {
                viewModel.uiState.first { state -> state.servers.any { it.config.id == smbConfig.id } }
            }

            viewModel.onServerConnect(smbConfig.id)
            withTimeout(5_000L) {
                registry.connectedServerIds.first { smbConfig.id in it }
            }

            queueManager.enqueue(
                TransferRequest(
                    jobId = "job-vm-disconnect",
                    operation = TransferOperation.COPY,
                    sources = listOf(localProvider.fileAt("${localVolume.rootPath}/upload.bin")),
                    destDirPath = "/dst",
                    destProviderId = smbConfig.id
                )
            )
            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
            assertTrue(remoteProvider.exists("/dst/upload.bin"))

            viewModel.onServerDisconnect(smbConfig.id)
            delay(50)
            allowResume.countDown()

            withTimeout(5_000L) {
                registry.connectedServerIds.first { smbConfig.id !in it }
            }
            withTimeout(5_000L) {
                queueManager.state.first { !it.isBusy }
            }

            val outcome = withTimeout(5_000L) { outcomes.receive() }
            assertTrue(outcome is TransferOutcome.Cancelled)
            assertEquals("job-vm-disconnect", outcome.jobId)
            assertTrue((outcome as TransferOutcome.Cancelled).leftoverPartials.isEmpty())

            assertFalse(registry.isServerConnected(smbConfig.id))
            assertFalse(remoteProvider.exists("/dst/upload.bin"))

            val disconnectedState = withTimeout(5_000L) {
                // Status server dan pane diperbarui dalam dua update berurutan; tunggu keduanya konsisten.
                viewModel.uiState.first { state ->
                    state.servers.firstOrNull { it.config.id == smbConfig.id }?.status ==
                        ServerConnectionStatus.DISCONNECTED &&
                        state.leftPane.nodes.none { it.file.providerId == smbConfig.id } &&
                        state.rightPane.nodes.none { it.file.providerId == smbConfig.id }
                }
            }
            val connectedInRegistry = registry.isServerConnected(smbConfig.id)
            val serverItem = disconnectedState.servers.first { it.config.id == smbConfig.id }
            assertFalse(connectedInRegistry)
            assertEquals(ServerConnectionStatus.DISCONNECTED, serverItem.status)
            assertEquals(connectedInRegistry, serverItem.status == ServerConnectionStatus.CONNECTED)
            assertEquals(
                connectedInRegistry,
                disconnectedState.leftPane.nodes.any { it.file.providerId == smbConfig.id }
            )
            assertEquals(
                connectedInRegistry,
                disconnectedState.rightPane.nodes.any { it.file.providerId == smbConfig.id }
            )

            val deleteIdx = events.indexOf("delete")
            val disconnectIdx = events.indexOf("disconnect")
            assertTrue("Event delete harus tercatat: $events", deleteIdx >= 0)
            assertTrue("Event disconnect harus tercatat: $events", disconnectIdx >= 0)
            assertTrue("Cleanup delete harus terjadi sebelum disconnect: $events", deleteIdx < disconnectIdx)
        } finally {
            allowResume.countDown()
            outcomeJob.cancelAndJoin()
            viewModel.viewModelScope.shutdownAndJoin()
            queueScope.shutdownAndJoin()
            mainDispatcher.close()
        }
    }

    private suspend fun CoroutineScope.shutdownAndJoin() {
        coroutineContext[Job]!!.cancelAndJoin()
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
        var onDelete: ((path: String) -> Unit)? = null
        var onDisconnect: (() -> Unit)? = null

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
