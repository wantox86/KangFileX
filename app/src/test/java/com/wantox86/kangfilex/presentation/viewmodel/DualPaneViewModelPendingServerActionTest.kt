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
import com.wantox86.kangfilex.domain.stream.RemoteStreamSource
import com.wantox86.kangfilex.domain.stream.StreamHub
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.model.PendingServerAction
import com.wantox86.kangfilex.presentation.model.ServerActionKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelPendingServerActionTest {

    private val localVolume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private val smbConfig = ServerConfig(
        id = "srv-smb-pending",
        label = "NAS Kantor",
        protocol = ProtocolType.SMB,
        host = "192.168.1.5",
        port = 445,
        rootPath = "/",
        username = "budi",
        shareName = "Share"
    )

    private class FakeVfsProvider(
        override val providerId: String,
        private val connectResult: Result<Unit> = Result.success(Unit)
    ) : VfsProvider {
        private var connected: Boolean = providerId == "local"

        override suspend fun connect(): Result<Unit> {
            if (connectResult.isSuccess) {
                connected = true
            }
            return connectResult
        }

        override suspend fun disconnect() {
            connected = false
        }

        override suspend fun isConnected(): Boolean = connected
        override suspend fun listFiles(path: String): Result<List<VfsFile>> = Result.success(emptyList())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream =
            ByteArrayOutputStream()

        override suspend fun createDirectory(path: String): Result<Unit> = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = Result.success(Unit)
        override suspend fun exists(path: String): Boolean = false
    }

    private class FakeStreamProvider(private val base: FakeVfsProvider) : VfsProvider by base, RemoteStreamSource {
        private val listeners = ArrayList<() -> Unit>()
        override var streamsClosed = false
            private set

        override fun openStream(path: String): RemoteFile = throw UnsupportedOperationException()

        override fun addStreamsClosedListener(listener: () -> Unit) {
            listeners.add(listener)
        }

        override suspend fun disconnect() {
            base.disconnect()
            streamsClosed = true
            listeners.forEach { it() }
        }
    }

    private class FakeServerDao : ServerDao {
        private val rows = linkedMapOf<String, ServerEntity>()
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

    private class FakeCredentialVault : CredentialVault {
        private val secrets = mutableMapOf<String, String>()

        override fun putSecret(serverId: String, secret: String) {
            secrets[serverId] = secret
        }

        override fun getSecret(serverId: String): String? = secrets[serverId]

        override fun deleteSecret(serverId: String) {
            secrets.remove(serverId)
        }
    }

    private data class PendingTestEnv(
        val viewModel: DualPaneViewModel,
        val repository: ServerRepository,
        val vault: FakeCredentialVault,
        val registry: VfsProviderRegistry,
        val queueScope: CoroutineScope
    ) {
        suspend fun close() {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun createEnv(
        dispatcher: CoroutineDispatcher,
        connectResult: Result<Unit> = Result.success(Unit)
    ): PendingTestEnv {
        val localProvider = FakeVfsProvider("local")
        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(providerId = cfg.id, connectResult = connectResult)
        }
        val dao = FakeServerDao()
        val vault = FakeCredentialVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher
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
        return PendingTestEnv(
            viewModel = viewModel,
            repository = repository,
            vault = vault,
            registry = registry,
            queueScope = queueScope
        )
    }

    @Test
    fun onServerDeleteRequestedSetsPendingAndDismissClearsWithoutDeleting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerDeleteRequested(smbConfig.id)
            assertEquals(
                PendingServerAction(smbConfig.id, ServerActionKind.DELETE),
                vm.uiState.value.pendingServerAction
            )

            vm.onServerActionDismiss()
            assertNull(vm.uiState.value.pendingServerAction)
            assertEquals(1, vm.uiState.value.servers.size)
            assertEquals(smbConfig.id, vm.uiState.value.servers.first().config.id)
        } finally {
            env.close()
        }
    }

    @Test
    fun onServerActionConfirmDeleteRemovesServerAndClearsPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerDeleteRequested(smbConfig.id)
            vm.onServerActionConfirm()
            assertNull(vm.uiState.value.pendingServerAction)

            advanceUntilIdle()
            assertTrue(vm.uiState.value.servers.isEmpty())
            assertNull(vm.uiState.value.pendingServerAction)
        } finally {
            env.close()
        }
    }

    @Test
    fun pendingServerActionPersistsInViewModelAcrossReads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerDeleteRequested(smbConfig.id)
            val expected = PendingServerAction(smbConfig.id, ServerActionKind.DELETE)
            assertEquals(expected, vm.uiState.value.pendingServerAction)

            advanceUntilIdle()
            assertEquals(expected, vm.uiState.value.pendingServerAction)
            assertEquals(expected, vm.uiState.value.pendingServerAction)
        } finally {
            env.close()
        }
    }

    @Test
    fun deleteServerDirectlyAutoDismissesPendingAction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerDeleteRequested(smbConfig.id)
            assertEquals(
                PendingServerAction(smbConfig.id, ServerActionKind.DELETE),
                vm.uiState.value.pendingServerAction
            )

            vm.deleteServer(smbConfig.id)
            advanceUntilIdle()

            assertNull(vm.uiState.value.pendingServerAction)
            assertTrue(vm.uiState.value.servers.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun onServerDeleteRequestedUnknownIdDoesNotSetPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerDeleteRequested("tidak-ada")
            assertNull(vm.uiState.value.pendingServerAction)
        } finally {
            env.close()
        }
    }

    @Test
    fun onServerEditAndDisconnectRequestedWhenNotInUseSkipPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            vm.onServerEditRequested(smbConfig.id)
            assertNotNull(vm.uiState.value.serverForm)
            assertEquals(smbConfig.id, vm.uiState.value.serverForm?.editing?.id)
            assertNull(vm.uiState.value.pendingServerAction)

            vm.onServerDisconnectRequested(smbConfig.id)
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingServerAction)
        } finally {
            env.close()
        }
    }

    @Test
    fun onServerActionConfirmWhenPendingNullIsNoOp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw")
            advanceUntilIdle()

            val before = vm.uiState.value
            assertNull(before.pendingServerAction)

            vm.onServerActionConfirm()
            advanceUntilIdle()

            assertEquals(before, vm.uiState.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun editingServerStopsItsStreams() = runTest { assertStreamStops { vm -> vm.saveServer(smbConfig, "pw2") } }

    @Test
    fun deletingServerStopsItsStreams() = runTest { assertStreamStops { vm -> vm.deleteServer(smbConfig.id) } }

    private suspend fun TestScope.assertStreamStops(action: (DualPaneViewModel) -> Unit) {
        val env = createEnv(StandardTestDispatcher(testScheduler))
        try {
            env.viewModel.saveServer(smbConfig, "pw")
            advanceUntilIdle()
            val source = FakeStreamProvider(FakeVfsProvider(smbConfig.id).also { it.connect() })
            env.registry.register(source)
            val hub = StreamHub()
            val token = hub.register(source, "/a.mp4", "a.mp4", 10, "video/mp4")
            assertNotNull(hub.entry(token))

            action(env.viewModel)
            advanceUntilIdle()

            assertTrue(source.streamsClosed)
            assertNull(hub.entry(token))
        } finally {
            env.close()
        }
    }
}
