package com.wantox86.kangfilex.presentation.viewmodel

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.CompletableDeferred
import com.wantox86.kangfilex.presentation.model.ServerTestState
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
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.ServerTestResult
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import com.wantox86.kangfilex.presentation.model.ServerFormState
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
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.wantox86.kangfilex.presentation.ui.components.testFailureFooter
import com.wantox86.kangfilex.data.repository.SecretRetypeRequiredException
import com.wantox86.kangfilex.data.net.SmbScanBindException
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_BIND_MESSAGE
import com.wantox86.kangfilex.presentation.model.secretRetypeMessage
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.data.net.DiscoveredSmbServer
import com.wantox86.kangfilex.data.net.SmbDiscovery
import com.wantox86.kangfilex.data.net.SmbScanEvent
import com.wantox86.kangfilex.data.smb.SmbShareLister
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_NO_LAN_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SHARES_RETYPE_PASSWORD_MESSAGE
import com.wantox86.kangfilex.presentation.model.SmbScanState
import com.wantox86.kangfilex.presentation.model.SmbShareListState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelServerFormTest {

    private val localVolume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private val smbConfig = ServerConfig(
        id = "srv-smb-form",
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
        private val connectResult: Result<Unit> = Result.success(Unit),
        private val connectGate: CompletableDeferred<Unit>? = null
    ) : VfsProvider {
        var disconnectCount: Int = 0
        private var connected: Boolean = providerId == "local"

        override suspend fun connect(): Result<Unit> {
            connectGate?.await()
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
        override suspend fun listFiles(path: String): Result<List<VfsFile>> = Result.success(emptyList())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream =
            ByteArrayOutputStream()

        override suspend fun createDirectory(path: String): Result<Unit> = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = Result.success(Unit)
        override suspend fun exists(path: String): Boolean = false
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

    private data class FormTestEnv(
        val viewModel: DualPaneViewModel,
        val repository: ServerRepository,
        val vault: FakeCredentialVault,
        val registry: VfsProviderRegistry,
        val queueScope: CoroutineScope,
        val capturedSecrets: MutableList<String?>
    ) {
        suspend fun close() {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun createEnv(
        dispatcher: CoroutineDispatcher,
        connectResult: Result<Unit> = Result.success(Unit),
        connectGate: CompletableDeferred<Unit>? = null,
        smbDiscovery: SmbDiscovery? = null,
        smbShareLister: SmbShareLister? = null
    ): FormTestEnv {
        val localProvider = FakeVfsProvider("local")
        val capturedSecrets = mutableListOf<String?>()
        val factory = VfsProviderFactory { cfg, secret ->
            capturedSecrets.add(secret)
            FakeVfsProvider(providerId = cfg.id, connectResult = connectResult, connectGate = connectGate)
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
            providerFactory = factory,
            smbDiscovery = smbDiscovery,
            smbShareLister = smbShareLister
        )
        return FormTestEnv(
            viewModel = viewModel,
            repository = repository,
            vault = vault,
            registry = registry,
            queueScope = queueScope,
            capturedSecrets = capturedSecrets
        )
    }

    @Test
    fun onAddServerClickSmbSetsServerFormState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onAddServerClick(RootNetworkSection.SMB)

            assertEquals(ServerFormState(RootNetworkSection.SMB, null), vm.uiState.value.serverForm)
        } finally {
            env.close()
        }
    }

    @Test
    fun onAddServerClickSftpOpensSftpForm() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        try {
            advanceUntilIdle()

            vm.onAddServerClick(RootNetworkSection.SFTP)

            assertEquals(ServerFormState(RootNetworkSection.SFTP, null), vm.uiState.value.serverForm)
        } finally {
            env.close()
        }
    }

    @Test
    fun onEditServerClickPopulatesEditingConfigAndDismissClearsForm() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.saveServer(smbConfig, "pw-tersimpan")
            advanceUntilIdle()

            vm.onEditServerClick(smbConfig.id)
            val form = vm.uiState.value.serverForm
            assertEquals(RootNetworkSection.SMB, form?.section)
            assertEquals(smbConfig.id, form?.editing?.id)

            vm.onServerFormDismiss()
            assertNull(vm.uiState.value.serverForm)
        } finally {
            env.close()
        }
    }

    @Test
    fun onEditServerClickUnknownIdEmitsSnackbarAndKeepsFormNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        val events = mutableListOf<UiEvent>()
        val eventJob = launch(dispatcher) {
            vm.events.collect { events.add(it) }
        }
        try {
            advanceUntilIdle()

            vm.onEditServerClick("tidak-ada")
            advanceUntilIdle()
            eventJob.cancelAndJoin()

            assertNull(vm.uiState.value.serverForm)
            val snackbars = events.filterIsInstance<UiEvent.ShowSnackbar>()
            assertTrue(snackbars.any { it.message == "Server tidak ditemukan" })
        } finally {
            eventJob.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun saveServerClosesServerFormBeforeInvokingOnSaved() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            vm.onAddServerClick(RootNetworkSection.SMB)
            assertEquals(RootNetworkSection.SMB, vm.uiState.value.serverForm?.section)

            var formWasNullWhenOnSavedCalled = false
            vm.saveServer(smbConfig, "pw-baru") {
                formWasNullWhenOnSavedCalled = vm.uiState.value.serverForm == null
            }
            advanceUntilIdle()

            assertNull(vm.uiState.value.serverForm)
            assertTrue(formWasNullWhenOnSavedCalled)
        } finally {
            env.close()
        }
    }

    @Test
    fun testServerConnectionForwardsProvidedPasswordOnSuccessAndFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val inputPassword = "pw-input-form"

        val successEnv = createEnv(dispatcher, connectResult = Result.success(Unit))
        var failureEnv: FormTestEnv? = null
        try {
            val successResult = successEnv.viewModel.testServerConnection(smbConfig, inputPassword)
            assertEquals(ServerTestResult.Success, successResult)
            assertEquals(1, successEnv.capturedSecrets.size)
            assertTrue(successEnv.capturedSecrets.first() == inputPassword)

            failureEnv = createEnv(
                dispatcher,
                connectResult = Result.failure(VfsConnectionException(ConnectionErrorKind.AUTH_FAILED))
            )
            val failureResult = failureEnv.viewModel.testServerConnection(smbConfig, inputPassword)
            assertTrue(failureResult is ServerTestResult.Failure)
            assertEquals(
                ConnectionErrorKind.AUTH_FAILED,
                (failureResult as ServerTestResult.Failure).kind
            )
            assertEquals(1, failureEnv.capturedSecrets.size)
            assertTrue(failureEnv.capturedSecrets.first() == inputPassword)
        } finally {
            failureEnv?.close()
            successEnv.close()
        }
    }

    @Test
    fun testServerConnectionUsesStoredPasswordWhenEditingWithoutNewPassword() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val storedPassword = "pw-lama-tersimpan"

        try {
            vm.saveServer(smbConfig, storedPassword)
            advanceUntilIdle()
            env.capturedSecrets.clear()

            val resultNull = vm.testServerConnection(smbConfig, null)
            assertEquals(ServerTestResult.Success, resultNull)
            assertEquals(1, env.capturedSecrets.size)
            assertTrue(env.capturedSecrets.first() == storedPassword)

            env.capturedSecrets.clear()
            val resultBlank = vm.testServerConnection(smbConfig, "   ")
            assertEquals(ServerTestResult.Success, resultBlank)
            assertEquals(1, env.capturedSecrets.size)
            assertTrue(env.capturedSecrets.first() == storedPassword)
        } finally {
            env.close()
        }
    }

    @Test
    fun testServerConnectionPassesNullSecretForAnonymousServer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val anonymousConfig = smbConfig.copy(anonymous = true)

        try {
            val result = vm.testServerConnection(anonymousConfig, "pw-harus-diabaikan")
            assertEquals(ServerTestResult.Success, result)
            assertEquals(1, env.capturedSecrets.size)
            assertNull(env.capturedSecrets.first())
        } finally {
            env.close()
        }
    }

    @Test
    fun serverTestRunsInViewModelAndKeepsResultForRecreatedForm() = runTest {
        val gate = CompletableDeferred<Unit>()
        val env = createEnv(StandardTestDispatcher(testScheduler), connectGate = gate)
        val vm = env.viewModel
        try {
            vm.onAddServerClick(RootNetworkSection.SMB)
            vm.onServerTestRequested(smbConfig, "rahasia")
            runCurrent()
            assertEquals(ServerTestState(running = true), vm.serverTest.value)

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(ServerTestState(result = ServerTestResult.Success), vm.serverTest.value)
            vm.onServerTestClear()
            assertEquals(ServerTestState(), vm.serverTest.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun editingFieldWhileTestingCancelsSoOldResultNeverAppears() = runTest {
        val gate = CompletableDeferred<Unit>()
        val env = createEnv(StandardTestDispatcher(testScheduler), connectGate = gate)
        val vm = env.viewModel
        try {
            vm.onAddServerClick(RootNetworkSection.SMB)
            vm.onServerTestRequested(smbConfig, "rahasia")
            runCurrent()

            vm.onServerTestClear() // field form berubah
            assertEquals(ServerTestState(), vm.serverTest.value)
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(ServerTestState(), vm.serverTest.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun dismissingFormCancelsRunningServerTest() = runTest {
        val gate = CompletableDeferred<Unit>()
        val env = createEnv(StandardTestDispatcher(testScheduler), connectGate = gate)
        val vm = env.viewModel
        try {
            vm.onAddServerClick(RootNetworkSection.SMB)
            vm.onServerTestRequested(smbConfig, "rahasia")
            runCurrent()

            vm.onServerFormDismiss()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(ServerTestState(), vm.serverTest.value)
        } finally {
            env.close()
        }
    }

    private class HangingDiscovery(private vararg val events: SmbScanEvent) : SmbDiscovery {
        var cancelled = false
        override fun scan(): Flow<SmbScanEvent> = flow {
            events.forEach { emit(it) }
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
    }

    private class RecordingLister : SmbShareLister {
        val secrets = mutableListOf<String?>()
        override suspend fun listShares(config: ServerConfig, secret: String?): List<String> {
            secrets.add(secret)
            return listOf("Media")
        }
    }

    @Test
    fun smbScanShowsResultsIncrementallySortedAndDismissCancelsIt() = runTest {
        val discovery = HangingDiscovery(
            SmbScanEvent.Named("192.168.1.10", "NAS"),
            SmbScanEvent.Found("192.168.1.10"),
            SmbScanEvent.Found("192.168.1.9"),
            SmbScanEvent.Progress(2, 253)
        )
        val env = createEnv(StandardTestDispatcher(testScheduler), smbDiscovery = discovery)
        val vm = env.viewModel
        try {
            vm.onAddServerClick(RootNetworkSection.SMB)
            vm.onSmbScanRequested()
            runCurrent()
            assertEquals(
                SmbScanState(
                    running = true,
                    scanned = 2,
                    total = 253,
                    servers = listOf(
                        DiscoveredSmbServer("192.168.1.9"),
                        DiscoveredSmbServer("192.168.1.10", "NAS")
                    )
                ),
                vm.smbScan.value
            )

            vm.onServerFormDismiss()
            advanceUntilIdle()
            assertTrue(discovery.cancelled)
            assertEquals(SmbScanState(), vm.smbScan.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun smbScanCancelKeepsFoundServersAndNoLanShowsMessage() = runTest {
        val discovery = HangingDiscovery(SmbScanEvent.Found("10.0.0.2"))
        val env = createEnv(StandardTestDispatcher(testScheduler), smbDiscovery = discovery)
        val noLan = createEnv(
            StandardTestDispatcher(testScheduler),
            smbDiscovery = object : SmbDiscovery {
                override fun scan(): Flow<SmbScanEvent> = flow { emit(SmbScanEvent.NoLan) }
            }
        )
        try {
            env.viewModel.onSmbScanRequested()
            runCurrent()
            env.viewModel.onSmbScanCancel()
            advanceUntilIdle()
            assertTrue(discovery.cancelled)
            assertEquals(false, env.viewModel.smbScan.value.running)
            assertEquals(1, env.viewModel.smbScan.value.servers.size)

            noLan.viewModel.onSmbScanRequested()
            advanceUntilIdle()
            assertEquals(SmbScanState(message = SMB_SCAN_NO_LAN_MESSAGE), noLan.viewModel.smbScan.value)
        } finally {
            noLan.close()
            env.close()
        }
    }

    @Test
    fun storedPasswordIsNotUsedToListSharesOnAnotherHost() = runTest {
        val lister = RecordingLister()
        val env = createEnv(StandardTestDispatcher(testScheduler), smbShareLister = lister)
        val vm = env.viewModel
        try {
            vm.saveServer(smbConfig, "pw-tersimpan")
            advanceUntilIdle()

            vm.onSmbSharesRequested(smbConfig, null)
            advanceUntilIdle()
            assertEquals(listOf<String?>("pw-tersimpan"), lister.secrets)
            assertEquals(SmbShareListState(shares = listOf("Media")), vm.smbShares.value)

            vm.onSmbSharesRequested(smbConfig.copy(host = "192.168.1.99"), null)
            advanceUntilIdle()
            assertEquals(1, lister.secrets.size)
            assertEquals(SmbShareListState(message = SMB_SHARES_RETYPE_PASSWORD_MESSAGE), vm.smbShares.value)

            vm.onSmbSharesClear()
            assertEquals(SmbShareListState(), vm.smbShares.value)
        } finally {
            env.close()
        }
    }

    private val sftpKeyConfig = smbConfig.copy(
        id = "srv-sftp-key",
        protocol = ProtocolType.SFTP,
        port = 22,
        shareName = null,
        authType = AuthType.PRIVATE_KEY
    )

    private val ftpesConfig = smbConfig.copy(
        id = "srv-ftpes",
        protocol = ProtocolType.FTPES,
        port = 21,
        shareName = null
    )

    @Test
    fun testConnectionNeverSendsStoredSecretToChangedEndpoint() = runTest {
        val env = createEnv(StandardTestDispatcher(testScheduler))
        val vm = env.viewModel
        try {
            for (saved in listOf(smbConfig, ftpesConfig, sftpKeyConfig)) {
                vm.saveServer(saved, "secret-lama")
                advanceUntilIdle()
                val changed = listOf(
                    saved.copy(host = "192.168.1.99"),
                    saved.copy(port = saved.port + 1),
                    saved.copy(protocol = if (saved == ftpesConfig) ProtocolType.FTP else ProtocolType.FTPS)
                )
                for (config in changed) {
                    env.capturedSecrets.clear()
                    val result = vm.testServerConnection(config, null)
                    assertEquals(
                        ServerTestResult.Failure(
                            ConnectionErrorKind.CONFIG_INVALID,
                            secretRetypeMessage(config),
                            canStillSave = false
                        ),
                        result
                    )
                    assertTrue(env.capturedSecrets.isEmpty())
                }
                // Secret yang diketik ulang boleh dipakai ke host baru.
                vm.testServerConnection(saved.copy(host = "192.168.1.99"), "secret-baru")
                assertEquals(listOf<String?>("secret-baru"), env.capturedSecrets)
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun saveWithChangedEndpointNeedsSecretAndChangesNothing() = runTest {
        val env = createEnv(StandardTestDispatcher(testScheduler))
        val vm = env.viewModel
        try {
            for (saved in listOf(smbConfig, ftpesConfig, sftpKeyConfig)) {
                vm.saveServer(saved, "secret-lama")
                advanceUntilIdle()
                vm.onEditServerClick(saved.id)
                val moved = saved.copy(host = "192.168.1.99")

                vm.saveServer(moved, null)
                advanceUntilIdle()

                assertEquals(secretRetypeMessage(moved), vm.serverTest.value.saveError)
                assertEquals(saved.id, vm.uiState.value.serverForm?.editing?.id)
                assertEquals(saved.host, env.repository.getServer(saved.id)?.host)
                assertTrue(env.repository.getPassword(saved.id) == "secret-lama")

                vm.saveServer(moved, "secret-baru")
                advanceUntilIdle()
                assertNull(vm.uiState.value.serverForm)
                assertEquals("192.168.1.99", env.repository.getServer(saved.id)?.host)
                assertTrue(env.repository.getPassword(saved.id) == "secret-baru")
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun saveKeepsSecretWhenEndpointIsUnchangedOrThereIsNothingToLeak() = runTest {
        val env = createEnv(StandardTestDispatcher(testScheduler))
        val vm = env.viewModel
        try {
            val named = smbConfig.copy(host = "nas.local")
            vm.saveServer(named, "secret-lama")
            advanceUntilIdle()
            vm.saveServer(named.copy(host = " NAS.local ", label = "Ganti nama"), null)
            advanceUntilIdle()
            assertNull(vm.serverTest.value.saveError)
            assertEquals("Ganti nama", env.repository.getServer(named.id)?.label)
            assertTrue(env.repository.getPassword(named.id) == "secret-lama")

            val noSecret = smbConfig.copy(id = "tanpa-secret")
            vm.saveServer(noSecret, null)
            advanceUntilIdle()
            vm.saveServer(noSecret.copy(host = "192.168.1.99"), null)
            advanceUntilIdle()
            assertEquals("192.168.1.99", env.repository.getServer(noSecret.id)?.host)

            // Anonymous menghapus secret, jadi pindah host tidak perlu isi ulang.
            vm.saveServer(named.copy(host = "192.168.1.98", anonymous = true), null)
            advanceUntilIdle()
            assertNull(env.repository.getPassword(named.id))
        } finally {
            env.close()
        }
    }

    @Test
    fun shareListIsCappedAndScanBindFailureHasItsOwnMessage() = runTest {
        val env = createEnv(
            StandardTestDispatcher(testScheduler),
            smbDiscovery = object : SmbDiscovery {
                override fun scan(): Flow<SmbScanEvent> = flow { throw SmbScanBindException(RuntimeException()) }
            },
            smbShareLister = object : SmbShareLister {
                override suspend fun listShares(config: ServerConfig, secret: String?) = List(500) { "s$it" }
            }
        )
        try {
            env.viewModel.onSmbSharesRequested(smbConfig, "pw")
            env.viewModel.onSmbScanRequested()
            advanceUntilIdle()
            assertEquals(DualPaneViewModel.MAX_LISTED_SHARES, env.viewModel.smbShares.value.shares.size)
            assertEquals(SmbScanState(message = SMB_SCAN_BIND_MESSAGE), env.viewModel.smbScan.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun repositoryItselfRefusesToKeepSecretForNewEndpoint() = runTest {
        val env = createEnv(StandardTestDispatcher(testScheduler))
        try {
            env.repository.save(smbConfig, "secret-lama")
            val error = runCatching { env.repository.save(smbConfig.copy(port = 1445), null) }.exceptionOrNull()
            assertTrue(error is SecretRetypeRequiredException)
            assertEquals(445, env.repository.getServer(smbConfig.id)?.port)
        } finally {
            env.close()
        }
    }

    @Test
    fun rejectedTestDoesNotPromiseThatSaveWorks() {
        assertTrue(testFailureFooter(canStillSave = true).contains("tetap dapat menyimpan"))
        assertTrue(!testFailureFooter(canStillSave = false).contains("tetap dapat menyimpan"))
    }
}
