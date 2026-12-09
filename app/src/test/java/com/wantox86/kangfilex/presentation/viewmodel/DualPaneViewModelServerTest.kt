package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.ServerEntity
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.CredentialUnavailableException
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.ServerTestResult
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.model.FileOpDialogState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import com.wantox86.kangfilex.presentation.model.ServerConnectionStatus
import kotlinx.coroutines.CoroutineDispatcher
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelServerTest {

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

    private class FakeVfsProvider(
        override val providerId: String,
        initialTree: Map<String, List<VfsFile>> = emptyMap(),
        private val connectResult: Result<Unit> = Result.success(Unit)
    ) : VfsProvider {
        private val tree: MutableMap<String, List<VfsFile>> = initialTree.toMutableMap()
        val listFilesCalls = mutableListOf<String>()
        var listFailure: Throwable? = null
        val createdDirectories = mutableListOf<String>()
        val renamedPaths = mutableListOf<Pair<String, String>>()
        val deletedPaths = mutableListOf<Pair<String, Boolean>>()
        val existsCalls = mutableListOf<String>()
        val existingPaths = mutableSetOf<String>().apply {
            addAll(tree.keys)
            tree.values.forEach { list -> list.forEach { add(it.path) } }
        }
        var disconnectCount: Int = 0
        private var connected: Boolean = providerId == "local"

        override suspend fun connect(): Result<Unit> {
            if (connectResult.isSuccess) {
                connected = true
            }
            return connectResult
        }

        override suspend fun disconnect() {
            connected = false
            disconnectCount++
        }

        override suspend fun isConnected(): Boolean = connected

        override suspend fun listFiles(path: String): Result<List<VfsFile>> {
            listFilesCalls.add(path)
            listFailure?.let { return Result.failure(it) }
            return Result.success(tree[path].orEmpty())
        }

        override suspend fun openInputStream(path: String): InputStream =
            ByteArrayInputStream(ByteArray(0))

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            existingPaths.add(path)
            return ByteArrayOutputStream()
        }

        override suspend fun createDirectory(path: String): Result<Unit> {
            createdDirectories.add(path)
            existingPaths.add(path)
            return Result.success(Unit)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            deletedPaths.add(path to recursive)
            existingPaths.remove(path)
            return Result.success(Unit)
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> {
            renamedPaths.add(oldPath to newPath)
            existingPaths.remove(oldPath)
            existingPaths.add(newPath)
            return Result.success(Unit)
        }

        override suspend fun exists(path: String): Boolean {
            existsCalls.add(path)
            return existingPaths.contains(path)
        }
    }

    private class FakeServerDao : ServerDao {
        private val rows = linkedMapOf<String, ServerEntity>()
        private val flow = MutableStateFlow<List<ServerEntity>>(emptyList())

        private fun sortedSnapshot(): List<ServerEntity> =
            rows.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

        override fun observeAll(): Flow<List<ServerEntity>> = flow

        var getAllFailure: (() -> Throwable?)? = null
        var getByIdFailure: Throwable? = null

        override suspend fun getAll(): List<ServerEntity> {
            getAllFailure?.invoke()?.let { throw it }
            return sortedSnapshot()
        }

        override suspend fun getById(id: String): ServerEntity? {
            getByIdFailure?.let { throw it }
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

    private class FakeCredentialVault : CredentialVault {
        private val secrets = mutableMapOf<String, String>()
        var getFailure: Throwable? = null
        var putFailure: Throwable? = null

        override fun putSecret(serverId: String, secret: String) {
            putFailure?.let { throw it }
            secrets[serverId] = secret
        }

        override fun getSecret(serverId: String): String? {
            getFailure?.let { throw it }
            return secrets[serverId]
        }

        override fun deleteSecret(serverId: String) {
            secrets.remove(serverId)
        }
    }

    private data class ServerTestEnv(
        val viewModel: DualPaneViewModel,
        val localProvider: FakeVfsProvider,
        val serverProviders: MutableMap<String, FakeVfsProvider>,
        val registry: VfsProviderRegistry,
        val repository: ServerRepository,
        val dao: FakeServerDao,
        val vault: FakeCredentialVault,
        val transferQueueManager: TransferQueueManager,
        val queueScope: CoroutineScope,
        val serviceStartCount: () -> Int
    ) {
        suspend fun close() {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun createEnv(
        dispatcher: CoroutineDispatcher,
        connectResult: Result<Unit> = Result.success(Unit),
        knownHostStore: com.wantox86.kangfilex.data.ssh.KnownHostStore? = null
    ): ServerTestEnv {
        val localRoot = localVolume.rootPath
        val localProvider = FakeVfsProvider(
            providerId = "local",
            initialTree = mapOf(
                localRoot to listOf(
                    VfsFile("Download", "$localRoot/Download", true, 0L, 0L, "local"),
                    VfsFile("notes.txt", "$localRoot/notes.txt", false, 512L, 1000L, "local")
                )
            )
        )
        val serverProviders = mutableMapOf<String, FakeVfsProvider>()
        val factory = VfsProviderFactory { cfg, _ ->
            serverProviders.getOrPut(cfg.id) {
                FakeVfsProvider(
                    providerId = cfg.id,
                    initialTree = mapOf(
                        "/" to listOf(
                            VfsFile("docs", "/docs", true, 0L, 0L, cfg.id),
                            VfsFile("remote.txt", "/remote.txt", false, 1024L, 2000L, cfg.id)
                        ),
                        "/docs" to listOf(
                            VfsFile("manual.pdf", "/docs/manual.pdf", false, 4096L, 3000L, cfg.id)
                        )
                    ),
                    connectResult = connectResult
                )
            }
        }
        val dao = FakeServerDao()
        val vault = FakeCredentialVault()
        val repository = ServerRepository(dao, vault)
        val registry = VfsProviderRegistry(localProvider)
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        var startCount = 0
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
            startTransferService = { startCount++ },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            providerRegistry = registry,
            serverRepository = repository,
            providerFactory = factory,
            knownHostStore = knownHostStore
        )
        return ServerTestEnv(
            viewModel = viewModel,
            localProvider = localProvider,
            serverProviders = serverProviders,
            registry = registry,
            repository = repository,
            dao = dao,
            vault = vault,
            transferQueueManager = queueManager,
            queueScope = queueScope,
            serviceStartCount = { startCount }
        )
    }

    @Test
    fun initCollectorSurvivesRebuildFailureAndProcessesNextEmission() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        var remainingFailures = 1
        env.dao.getAllFailure = {
            if (remainingFailures > 0) {
                remainingFailures--
                RuntimeException("db rusak host=192.168.1.5 secret-token-xyz")
            } else {
                null
            }
        }

        val events = mutableListOf<UiEvent>()
        val eventJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.events.collect { events.add(it) }
        }

        try {
            // Emisi pertama dari collector init gagal: tidak crash, snackbar generik muncul.
            advanceUntilIdle()

            assertEquals(0, remainingFailures)
            assertTrue(vm.uiState.value.servers.isEmpty())
            val messages = events.filterIsInstance<UiEvent.ShowSnackbar>().map { it.message }
            assertTrue("messages=$messages", messages.any { it == "Gagal memuat daftar server" })
            assertTrue(
                messages.none {
                    it.contains("db rusak") || it.contains("192.168.1.5") || it.contains("secret-token-xyz")
                }
            )

            // Emisi berikutnya langsung dari repository (observeServers): collector masih hidup dan membangun state normal.
            env.repository.save(smbConfig, "secret-token-xyz")
            advanceUntilIdle()

            assertEquals(1, vm.uiState.value.servers.size)
            assertEquals(smbConfig.id, vm.uiState.value.servers.first().config.id)
            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)
        } finally {
            eventJob.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun disconnectFailureShowsSafeSnackbarAndKeepsStateConsistent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "secret-test-value")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertEquals(ServerConnectionStatus.CONNECTED, vm.uiState.value.servers.first().status)

            val events = mutableListOf<UiEvent>()
            val eventJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            env.dao.getByIdFailure = IllegalStateException("gagal baca db host=192.168.1.5 secret-test-value")
            vm.onServerDisconnect(smbConfig.id)
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            // Exception terjadi sebelum disconnect: registry, status server, dan root di kedua pane tetap konsisten CONNECTED.
            val connectedInRegistry = env.registry.isServerConnected(smbConfig.id)
            assertTrue(connectedInRegistry)
            val serverItem = vm.uiState.value.servers.first { it.config.id == smbConfig.id }
            assertEquals(ServerConnectionStatus.CONNECTED, serverItem.status)
            assertEquals(connectedInRegistry, serverItem.status == ServerConnectionStatus.CONNECTED)
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.leftPane.nodes.any { it.file.providerId == smbConfig.id && it.depth == 0 }
            )
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.rightPane.nodes.any { it.file.providerId == smbConfig.id && it.depth == 0 }
            )
            val messages = events.filterIsInstance<UiEvent.ShowSnackbar>().map { it.message }
            assertTrue("messages=$messages", messages.any { it == "Gagal memutus koneksi server" })
            assertTrue(messages.none { it.contains("secret-test-value") || it.contains("192.168.1.5") })
        } finally {
            env.close()
        }
    }

    @Test
    fun disconnectSucceedsInRegistryWhenRebuildFailsKeepsUiConsistentViaSync() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "secret-disconnect-test")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            assertTrue(env.registry.isServerConnected(smbConfig.id))
            assertEquals(
                ServerConnectionStatus.CONNECTED,
                vm.uiState.value.servers.first { it.config.id == smbConfig.id }.status
            )
            assertTrue(vm.uiState.value.leftPane.nodes.any { it.file.providerId == smbConfig.id && it.depth == 0 })
            assertTrue(vm.uiState.value.rightPane.nodes.any { it.file.providerId == smbConfig.id && it.depth == 0 })

            val events = mutableListOf<UiEvent>()
            val eventJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            // Disconnect di registry sukses, tetapi rebuildServerState() (repo.getServers()) gagal.
            env.dao.getAllFailure = {
                IllegalStateException("rebuild gagal host=192.168.1.5 secret-disconnect-test")
            }
            vm.onServerDisconnect(smbConfig.id)
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            // Registry sudah DISCONNECTED; UI harus selaras lewat syncServerStatusFromRegistry (bukan CONNECTED basi).
            val connectedInRegistry = env.registry.isServerConnected(smbConfig.id)
            assertFalse(connectedInRegistry)
            val serverItem = vm.uiState.value.servers.first { it.config.id == smbConfig.id }
            assertEquals(ServerConnectionStatus.DISCONNECTED, serverItem.status)
            assertEquals(connectedInRegistry, serverItem.status == ServerConnectionStatus.CONNECTED)
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.leftPane.nodes.any { it.file.providerId == smbConfig.id }
            )
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.rightPane.nodes.any { it.file.providerId == smbConfig.id }
            )
            assertEquals("local", vm.uiState.value.leftPane.focusedProviderId)

            val messages = events.filterIsInstance<UiEvent.ShowSnackbar>().map { it.message }
            assertTrue("messages=$messages", messages.any { it == "Gagal memutus koneksi server" })
            assertTrue(messages.none { it.contains("Terputus dari") })
            assertTrue(
                messages.none {
                    it.contains("rebuild gagal") || it.contains("192.168.1.5") || it.contains("secret-disconnect-test")
                }
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun saveAndConnectServerAddsRootsFocusesActivePaneAndLoadsFromServerProvider() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            vm.saveServer(smbConfig, "secret-test-value")
            advanceUntilIdle()

            assertEquals(1, vm.uiState.value.servers.size)
            assertEquals(smbConfig.id, vm.uiState.value.servers.first().config.id)
            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)

            env.localProvider.listFilesCalls.clear()

            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            assertEquals(ServerConnectionStatus.CONNECTED, vm.uiState.value.servers.first().status)

            val leftNodes = vm.uiState.value.leftPane.nodes
            val rightNodes = vm.uiState.value.rightPane.nodes
            val leftLocalIdx = leftNodes.indexOfFirst { it.file.providerId == "local" && it.depth == 0 }
            val leftServerIdx = leftNodes.indexOfFirst { it.file.providerId == smbConfig.id && it.depth == 0 }
            val rightLocalIdx = rightNodes.indexOfFirst { it.file.providerId == "local" && it.depth == 0 }
            val rightServerIdx = rightNodes.indexOfFirst { it.file.providerId == smbConfig.id && it.depth == 0 }

            assertTrue(leftLocalIdx >= 0 && leftServerIdx > leftLocalIdx)
            assertTrue(rightLocalIdx >= 0 && rightServerIdx > rightLocalIdx)

            val activePane = vm.uiState.value.leftPane
            assertEquals(smbConfig.id, activePane.focusedProviderId)
            assertEquals("/", activePane.focusedPath)
            assertEquals("smb://192.168.1.5/Share", activePane.focusedDisplayUri)
            assertEquals(listOf("smb://192.168.1.5/Share"), activePane.breadcrumbs.map { it.label })
            assertNull(activePane.activeVolume)
            assertTrue(leftNodes.any { it.file.name == "remote.txt" && it.file.providerId == smbConfig.id })

            val serverProvider = env.serverProviders[smbConfig.id]
            assertNotNull(serverProvider)
            assertTrue(serverProvider!!.listFilesCalls.contains("/"))
            assertTrue(env.localProvider.listFilesCalls.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun hostKeyFailureWhileListingDropsSessionSoBadgeIsNotStale() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        try {
            vm.onPermissionChanged(true)
            vm.saveServer(smbConfig, "secret-test-value")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertEquals(ServerConnectionStatus.CONNECTED, vm.uiState.value.servers.first().status)

            // Server restart/MITM: reconnect saat listing ditolak karena host key.
            val sp = env.serverProviders.getValue(smbConfig.id)
            sp.listFailure = VfsConnectionException(ConnectionErrorKind.HOST_KEY_CHANGED)
            vm.onRefreshBoth()
            advanceUntilIdle()

            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)
            assertEquals(1, sp.disconnectCount)
            assertFalse(env.registry.isServerConnected(smbConfig.id))
        } finally {
            env.close()
        }
    }

    @Test
    fun ordinaryListingFailureKeepsSessionConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        try {
            vm.onPermissionChanged(true)
            vm.saveServer(smbConfig, "secret-test-value")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            env.serverProviders.getValue(smbConfig.id).listFailure = java.io.IOException("Permission denied")
            vm.onRefreshBoth()
            advanceUntilIdle()

            assertEquals(ServerConnectionStatus.CONNECTED, vm.uiState.value.servers.first().status)
        } finally {
            env.close()
        }
    }

    @Test
    fun deletingKnownHostDisconnectsLiveSftpSessionForThatHostPort() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = com.wantox86.kangfilex.data.ssh.FakeKnownHostStore()
        val env = createEnv(dispatcher, knownHostStore = store)
        val vm = env.viewModel
        val sftp = smbConfig.copy(id = "srv-sftp", protocol = ProtocolType.SFTP, host = "Files.Example.test", port = 22, shareName = null)
        val other = smbConfig.copy(id = "srv-other", protocol = ProtocolType.SFTP, host = "other.test", port = 22, shareName = null)
        val known = com.wantox86.kangfilex.data.ssh.KnownHost("files.example.test", 22, "ssh-ed25519", "SHA256:abc", 1L)
        store.replaceAll(known)
        try {
            vm.onPermissionChanged(true)
            vm.saveServer(sftp, "pw"); vm.saveServer(other, "pw")
            advanceUntilIdle()
            vm.onServerConnect(sftp.id); vm.onServerConnect(other.id)
            advanceUntilIdle()
            assertTrue(env.registry.isServerConnected(sftp.id) && env.registry.isServerConnected(other.id))

            vm.onKnownHostDelete(known)
            advanceUntilIdle()

            assertFalse("sesi host yang dicabut harus putus", env.registry.isServerConnected(sftp.id))
            assertTrue("host lain tak terpengaruh", env.registry.isServerConnected(other.id))
            assertEquals(1, env.serverProviders.getValue(sftp.id).disconnectCount)
        } finally {
            env.close()
        }
    }

    @Test
    fun connectFailureKeepsDisconnectedEmitsSafeSnackbarAndDoesNotAddRoot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(
            dispatcher = dispatcher,
            connectResult = Result.failure(VfsConnectionException(ConnectionErrorKind.AUTH_FAILED))
        )
        val vm = env.viewModel
        val testPassword = "ultra-secret-password-99"

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, testPassword)
            advanceUntilIdle()

            val events = mutableListOf<UiEvent>()
            val eventJob = backgroundScope.launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)
            assertFalse(env.registry.isServerConnected(smbConfig.id))
            assertTrue(vm.uiState.value.leftPane.nodes.none { it.file.providerId == smbConfig.id })
            assertTrue(vm.uiState.value.rightPane.nodes.none { it.file.providerId == smbConfig.id })

            val snackbars = events.filterIsInstance<UiEvent.ShowSnackbar>()
            assertTrue(snackbars.isNotEmpty())
            assertTrue(snackbars.any { it.message.isNotBlank() })
            assertTrue(snackbars.none { it.message.contains(testPassword) })
        } finally {
            env.close()
        }
    }

    @Test
    fun disconnectRemovesServerRootsFromBothPanesAndRestoresLocalFocus() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "pwd-1")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            assertTrue(env.registry.connectedServerIds.value.contains(smbConfig.id))
            assertTrue(env.registry.isServerConnected(smbConfig.id))
            assertEquals(smbConfig.id, vm.uiState.value.leftPane.focusedProviderId)

            vm.onServerDisconnect(smbConfig.id)
            advanceUntilIdle()

            val connectedInRegistry = env.registry.isServerConnected(smbConfig.id)
            assertFalse(env.registry.connectedServerIds.value.contains(smbConfig.id))
            assertFalse(connectedInRegistry)
            val serverItem = vm.uiState.value.servers.first { it.config.id == smbConfig.id }
            assertEquals(ServerConnectionStatus.DISCONNECTED, serverItem.status)
            assertEquals(connectedInRegistry, serverItem.status == ServerConnectionStatus.CONNECTED)
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.leftPane.nodes.any { it.file.providerId == smbConfig.id }
            )
            assertEquals(
                connectedInRegistry,
                vm.uiState.value.rightPane.nodes.any { it.file.providerId == smbConfig.id }
            )
            assertEquals("local", vm.uiState.value.leftPane.focusedProviderId)
            assertEquals(localVolume.rootPath, vm.uiState.value.leftPane.focusedPath)
        } finally {
            env.close()
        }
    }

    @Test
    fun fileOperationsOnServerNodesRouteToServerProviderWithoutTouchingLocal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "pwd-2")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()

            val serverProvider = env.serverProviders[smbConfig.id]!!
            env.localProvider.createdDirectories.clear()
            env.localProvider.renamedPaths.clear()
            env.localProvider.deletedPaths.clear()

            // New Folder on server root uses dialog.providerId
            vm.onNewFolderClick()
            val newFolderDialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.NewFolder
            assertNotNull(newFolderDialog)
            assertEquals("/", newFolderDialog?.parentPath)
            assertEquals(smbConfig.id, newFolderDialog?.providerId)

            vm.onNewFolderConfirm("FolderBaru")
            advanceUntilIdle()
            assertEquals(listOf("/FolderBaru"), serverProvider.createdDirectories)
            assertTrue(env.localProvider.createdDirectories.isEmpty())

            // Rename file on server
            val remoteFileNode = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == smbConfig.id && it.file.name == "remote.txt"
            }
            vm.onNodeCheckboxToggle(PaneId.LEFT, remoteFileNode.id)
            vm.onRenameClick()
            vm.onRenameConfirm("remote_renamed.txt")
            advanceUntilIdle()
            assertEquals(listOf("/remote.txt" to "/remote_renamed.txt"), serverProvider.renamedPaths)
            assertTrue(env.localProvider.renamedPaths.isEmpty())

            // Delete folder on server
            val remoteDirNode = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == smbConfig.id && it.file.name == "docs"
            }
            vm.onNodeCheckboxToggle(PaneId.LEFT, remoteDirNode.id)
            vm.onDeleteClick()
            vm.onDeleteConfirm()
            advanceUntilIdle()
            assertEquals(listOf("/docs" to true), serverProvider.deletedPaths)
            assertTrue(env.localProvider.deletedPaths.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun copyLocalToServerAndMixedProviderSelectionEnqueueExpectedJobs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        var eventJob: Job? = null

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "pwd-3")
            advanceUntilIdle()

            // Connect with RIGHT pane active so RIGHT pane focuses on server root
            vm.setActivePane(PaneId.RIGHT)
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertEquals(smbConfig.id, vm.uiState.value.rightPane.focusedProviderId)
            assertEquals("/", vm.uiState.value.rightPane.focusedPath)

            // Part 1: Copy local file from LEFT pane to server focused on RIGHT pane
            val localFileNode = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == "local" && it.file.name == "notes.txt"
            }
            vm.onNodeCheckboxToggle(PaneId.LEFT, localFileNode.id)

            val events = mutableListOf<UiEvent>()
            eventJob = launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            vm.onCopyClick()
            assertEquals(1, vm.transferState.value.queuedCount)
            assertEquals(1, env.serviceStartCount())

            advanceUntilIdle()
            assertTrue(
                "events=$events",
                events.filterIsInstance<UiEvent.ShowSnackbar>()
                    .any { it.message == "Transfer dimulai" }
            )

            // Part 2: Mixed local + server selection in LEFT pane enqueues 2 jobs
            val leftServerRoot = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == smbConfig.id && it.depth == 0
            }
            vm.onNodeClick(PaneId.LEFT, leftServerRoot)
            advanceUntilIdle()

            val leftLocalFile = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == "local" && it.file.name == "notes.txt"
            }
            val leftServerFile = vm.uiState.value.leftPane.nodes.first {
                it.file.providerId == smbConfig.id && it.file.name == "remote.txt"
            }
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftLocalFile.id)
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftServerFile.id)

            vm.onCopyClick()
            assertEquals(2, vm.transferState.value.queuedCount)
            assertEquals(2, env.serviceStartCount())

            env.transferQueueManager.cancelAll()
            advanceUntilIdle()
            eventJob.cancelAndJoin()
        } finally {
            eventJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun deleteServerRemovesFromRepositoryUiStateAndVault() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pwd-delete-check")
            advanceUntilIdle()
            assertNotNull(env.vault.getSecret(smbConfig.id))
            assertEquals(1, vm.uiState.value.servers.size)

            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertTrue(env.registry.isServerConnected(smbConfig.id))

            vm.deleteServer(smbConfig.id)
            advanceUntilIdle()

            assertNull(env.repository.getServer(smbConfig.id))
            assertTrue(vm.uiState.value.servers.isEmpty())
            assertNull(env.vault.getSecret(smbConfig.id))
            assertFalse(env.registry.isServerConnected(smbConfig.id))
        } finally {
            env.close()
        }
    }

    @Test
    fun saveServerOnConnectedServerDisconnectsFirst() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pwd-initial")
            advanceUntilIdle()
            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            assertTrue(env.registry.isServerConnected(smbConfig.id))

            val serverProvider = env.serverProviders[smbConfig.id]!!
            var onSavedCalled = false
            val updated = smbConfig.copy(label = "NAS Baru")
            vm.saveServer(updated, null) { onSavedCalled = true }
            advanceUntilIdle()

            assertTrue(onSavedCalled)
            assertFalse(env.registry.isServerConnected(smbConfig.id))
            assertTrue(serverProvider.disconnectCount >= 1)
            assertEquals("NAS Baru", vm.uiState.value.servers.first().config.label)
            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)
        } finally {
            env.close()
        }
    }

    @Test
    fun serverActionsAreSafeNoOpsWhenRegistryAndRepositoryAreNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localProvider = FakeVfsProvider(providerId = "local")
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher
        )
        val vm = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher
        )

        try {
            vm.saveServer(smbConfig, "pwd-noop")
            vm.onServerClick(smbConfig.id)
            vm.onServerConnect(smbConfig.id)
            vm.onServerDisconnect(smbConfig.id)
            vm.deleteServer(smbConfig.id)
            advanceUntilIdle()

            assertTrue(vm.uiState.value.servers.isEmpty())
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun onServerConnectHandlesCredentialUnavailableWithoutConnectingOrCrashing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            vm.saveServer(smbConfig, "uji-password-awal")
            advanceUntilIdle()

            env.vault.getFailure = CredentialUnavailableException()

            val events = mutableListOf<UiEvent>()
            val eventJob = backgroundScope.launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            vm.onServerConnect(smbConfig.id)
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            assertFalse(env.registry.isServerConnected(smbConfig.id))
            assertTrue(env.serverProviders.isEmpty())
            assertEquals(ServerConnectionStatus.DISCONNECTED, vm.uiState.value.servers.first().status)
            assertTrue(vm.uiState.value.servers.first().status != ServerConnectionStatus.CONNECTING)

            val snackbars = events.filterIsInstance<UiEvent.ShowSnackbar>()
            assertTrue(snackbars.any { it.message.contains("Kunci enkripsi tidak bisa dibuka") })
        } finally {
            env.close()
        }
    }

    @Test
    fun testServerConnectionReturnsConfigInvalidWhenVaultUnavailableWithoutCallingFactory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            env.vault.getFailure = CredentialUnavailableException()

            val result = vm.testServerConnection(smbConfig, null)

            assertTrue(result is ServerTestResult.Failure)
            val failure = result as ServerTestResult.Failure
            assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure.kind)
            assertTrue(failure.message.contains("Kunci enkripsi tidak bisa dibuka"))
            assertTrue(env.serverProviders.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun saveServerShowsSnackbarAndKeepsFormOpenWhenVaultPutFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            vm.onAddServerClick(RootNetworkSection.SMB)
            assertNotNull(vm.uiState.value.serverForm)

            env.vault.putFailure = CredentialUnavailableException()

            val events = mutableListOf<UiEvent>()
            val eventJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            var onSavedCalled = false
            vm.saveServer(smbConfig, "uji-password-simpan") { onSavedCalled = true }
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            assertFalse(onSavedCalled)
            assertNotNull(vm.uiState.value.serverForm)
            assertNull(env.repository.getServer(smbConfig.id))
            assertTrue(vm.uiState.value.servers.isEmpty())

            val snackbars = events.filterIsInstance<UiEvent.ShowSnackbar>()
            assertTrue("events=$events", snackbars.any { it.message.contains("password tidak bisa disimpan") })
        } finally {
            env.close()
        }
    }
}
