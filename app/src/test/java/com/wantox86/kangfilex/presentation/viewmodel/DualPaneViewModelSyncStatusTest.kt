package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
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
import com.wantox86.kangfilex.presentation.model.ServerConnectionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelSyncStatusTest {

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
    fun disconnectFailureSerializesSyncWithRebuildWithoutDeadlockAndMatchesRegistry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val queueJob = SupervisorJob()
        val queueScope = CoroutineScope(queueJob + dispatcher)

        val localProvider = FakeSimpleVfsProvider(
            providerId = "local",
            initialTree = mapOf(
                localVolume.rootPath to listOf(
                    VfsFile("notes.txt", "${localVolume.rootPath}/notes.txt", false, 16L, 1000L, "local")
                )
            )
        )
        val remoteProvider = FakeSimpleVfsProvider(
            providerId = smbConfig.id,
            initialTree = mapOf(
                "/" to listOf(
                    VfsFile("remote.txt", "/remote.txt", false, 32L, 2000L, smbConfig.id)
                )
            )
        )
        val dao = ControlledServerDao()
        val vault = InMemoryVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val factory = VfsProviderFactory { _, _ -> remoteProvider }
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> registry.findProvider(id) }
        )
        val viewModel = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            providerRegistry = registry,
            serverRepository = repository,
            providerFactory = factory
        )

        val rebuildEnteredGetAll = CompletableDeferred<Unit>()
        val releaseRebuildGetAll = CompletableDeferred<Unit>()
        val events = mutableListOf<UiEvent>()
        val eventJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events.add(it) }
        }

        try {
            viewModel.onPermissionChanged(true)
            advanceUntilIdle()
            viewModel.saveServer(smbConfig, "pwd-uji")
            advanceUntilIdle()
            viewModel.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertEquals(ServerConnectionStatus.CONNECTED, viewModel.uiState.value.servers.first().status)
            assertTrue(viewModel.uiState.value.leftPane.nodes.any { it.file.providerId == smbConfig.id })

            // Tahan rebuildServerState di getAll() agar rebuildMutex pasti sedang dipegang
            // sebelum jalur gagal onServerDisconnect memanggil syncServerStatusFromRegistry().
            dao.onGetAll = {
                rebuildEnteredGetAll.complete(Unit)
                releaseRebuildGetAll.await()
            }
            registry.unregister(smbConfig.id)
            advanceUntilIdle()
            assertTrue(rebuildEnteredGetAll.isCompleted)

            // Jalur gagal onServerDisconnect harus menunggu rebuildMutex (terserialisasi).
            dao.onGetById = {
                throw IllegalStateException("kegagalan db rahasia")
            }
            viewModel.onServerDisconnect(smbConfig.id)
            advanceUntilIdle()

            assertTrue(
                events.filterIsInstance<UiEvent.ShowSnackbar>()
                    .none { it.message.contains("Gagal memutus koneksi server") }
            )

            // Lepaskan rebuild: syncServerStatusFromRegistry harus selesai tanpa deadlock
            // dan menyelaraskan status UI + root server dengan registry.
            releaseRebuildGetAll.complete(Unit)
            advanceUntilIdle()

            assertFalse(registry.isServerConnected(smbConfig.id))
            assertEquals(ServerConnectionStatus.DISCONNECTED, viewModel.uiState.value.servers.first().status)
            assertTrue(viewModel.uiState.value.leftPane.nodes.none { it.file.providerId == smbConfig.id })
            assertTrue(viewModel.uiState.value.rightPane.nodes.none { it.file.providerId == smbConfig.id })

            val messages = events.filterIsInstance<UiEvent.ShowSnackbar>().map { it.message }
            assertTrue(messages.any { it.contains("Gagal memutus koneksi server") })
            assertTrue(messages.none { it.contains("rahasia") })
        } finally {
            releaseRebuildGetAll.complete(Unit)
            eventJob.cancelAndJoin()
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueJob.cancel()
            queueJob.join()
        }
    }

    @Test
    fun serversInUseFlowReflectsTransferQueueManagerState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val queueJob = SupervisorJob()
        val queueScope = CoroutineScope(queueJob + dispatcher)

        val transferStarted = CompletableDeferred<Unit>()
        val releaseTransfer = CompletableDeferred<Unit>()

        val localProvider = FakeSimpleVfsProvider(
            providerId = "local",
            initialTree = mapOf(
                localVolume.rootPath to listOf(
                    VfsFile("upload.txt", "${localVolume.rootPath}/upload.txt", false, 4L, 1000L, "local")
                )
            )
        )
        val remoteProvider = FakeSimpleVfsProvider(
            providerId = smbConfig.id,
            initialTree = mapOf("/" to emptyList()),
            onBeforeOpenOutput = {
                transferStarted.complete(Unit)
                releaseTransfer.await()
            }
        )
        val dao = ControlledServerDao()
        val vault = InMemoryVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val factory = VfsProviderFactory { _, _ -> remoteProvider }
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> registry.findProvider(id) }
        )
        val viewModel = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            providerRegistry = registry,
            serverRepository = repository,
            providerFactory = factory
        )

        try {
            viewModel.saveServer(smbConfig, "pwd-uji")
            advanceUntilIdle()
            viewModel.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            assertTrue(viewModel.serversInUse.value.isEmpty())
            assertFalse(viewModel.isServerInUseByTransfer(smbConfig.id))

            queueManager.enqueue(
                TransferRequest(
                    jobId = "job-vm-in-use",
                    operation = TransferOperation.COPY,
                    sources = listOf(
                        VfsFile("upload.txt", "${localVolume.rootPath}/upload.txt", false, 4L, 1000L, "local")
                    ),
                    destDirPath = "/",
                    destProviderId = smbConfig.id
                )
            )
            advanceUntilIdle()
            assertTrue(transferStarted.isCompleted)
            assertEquals(setOf("local", smbConfig.id), viewModel.serversInUse.value)
            assertTrue(viewModel.isServerInUseByTransfer(smbConfig.id))

            releaseTransfer.complete(Unit)
            advanceUntilIdle()
            assertTrue(viewModel.serversInUse.value.isEmpty())
            assertFalse(viewModel.isServerInUseByTransfer(smbConfig.id))
        } finally {
            releaseTransfer.complete(Unit)
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueJob.cancel()
            queueJob.join()
        }
    }

    private class ControlledServerDao : ServerDao {
        private val rows = linkedMapOf<String, ServerEntity>()
        private val flow = MutableStateFlow<List<ServerEntity>>(emptyList())

        var onGetAll: (suspend () -> Unit)? = null
        var onGetById: (suspend (String) -> Unit)? = null

        private fun sortedSnapshot(): List<ServerEntity> =
            rows.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

        override fun observeAll(): Flow<List<ServerEntity>> = flow

        override suspend fun getAll(): List<ServerEntity> {
            onGetAll?.invoke()
            return sortedSnapshot()
        }

        override suspend fun getById(id: String): ServerEntity? {
            onGetById?.invoke(id)
            return rows[id]
        }

        override suspend fun upsert(entity: ServerEntity) {
            rows[entity.id] = entity
            flow.value = sortedSnapshot()
        }

        override suspend fun deleteById(id: String) {
            rows.remove(id)
            flow.value = sortedSnapshot()
        }
    }

    private class InMemoryVault : CredentialVault {
        private val secrets = mutableMapOf<String, String>()
        override fun putSecret(serverId: String, secret: String) {
            secrets[serverId] = secret
        }

        override fun getSecret(serverId: String): String? = secrets[serverId]
        override fun deleteSecret(serverId: String) {
            secrets.remove(serverId)
        }
    }

    private class FakeSimpleVfsProvider(
        override val providerId: String,
        initialTree: Map<String, List<VfsFile>> = emptyMap(),
        private val onBeforeOpenOutput: (suspend () -> Unit)? = null
    ) : VfsProvider {
        private val tree: MutableMap<String, List<VfsFile>> = initialTree.toMutableMap()
        private val existingPaths = mutableSetOf<String>().apply {
            add("/")
            addAll(tree.keys)
            tree.values.forEach { list -> list.forEach { add(it.path) } }
        }
        private var connected: Boolean = providerId == "local"

        override suspend fun connect(): Result<Unit> {
            connected = true
            return Result.success(Unit)
        }

        override suspend fun disconnect() {
            connected = false
        }

        override suspend fun isConnected(): Boolean = connected

        override suspend fun listFiles(path: String): Result<List<VfsFile>> =
            Result.success(tree[path].orEmpty())

        override suspend fun openInputStream(path: String): InputStream =
            ByteArrayInputStream("data".toByteArray())

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            onBeforeOpenOutput?.invoke()
            existingPaths.add(path)
            return ByteArrayOutputStream()
        }

        override suspend fun createDirectory(path: String): Result<Unit> {
            existingPaths.add(path)
            return Result.success(Unit)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            existingPaths.remove(path)
            return Result.success(Unit)
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())

        override suspend fun exists(path: String): Boolean = existingPaths.contains(path)
    }
}
