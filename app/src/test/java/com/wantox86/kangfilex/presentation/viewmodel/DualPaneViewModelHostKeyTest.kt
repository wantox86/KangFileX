package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.ssh.FakeKnownHostStore
import com.wantox86.kangfilex.data.ssh.HostKeyPromptCoordinator
import com.wantox86.kangfilex.data.ssh.KnownHost
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
class DualPaneViewModelHostKeyTest {

    private class LocalFake : VfsProvider {
        override val providerId = "local"
        override suspend fun connect(): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String): Result<List<VfsFile>> = Result.success(emptyList())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = false
    }

    private val volume = StorageVolumeInfo("v", "Internal", "/storage/emulated/0", 1L, 0L, 1L)
    private val prompt = HostKeyPrompt("h", 22, "ssh-ed25519", "SHA256:abc")

    private class Env(
        val vm: DualPaneViewModel,
        val coordinator: HostKeyPromptCoordinator,
        val store: FakeKnownHostStore,
        private val queueScope: CoroutineScope
    ) {
        suspend fun close() {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun env(dispatcher: kotlinx.coroutines.CoroutineDispatcher): Env {
        val local = LocalFake()
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queue = TransferQueueManager(vfsProvider = local, scope = queueScope, ioDispatcher = dispatcher)
        val coordinator = HostKeyPromptCoordinator(detachGraceMs = 0)
        val store = FakeKnownHostStore()
        val vm = DualPaneViewModel(
            vfsProvider = local,
            storageVolumeProvider = object : StorageVolumeProvider {
                override fun getVolumes() = listOf(volume)
            },
            transferQueueManager = queue,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            hostKeyCoordinator = coordinator,
            knownHostStore = store
        )
        return Env(vm, coordinator, store, queueScope)
    }

    @Test
    fun uiDecisionIsForwardedToWaitingConfirmation() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val e = env(d)
        try {
            e.vm.setHostKeyUiAttached(true)
            val result = async { e.coordinator.confirm(prompt) }
            advanceUntilIdle()
            val pending = e.vm.hostKeyPrompt.value
            assertNotNull(pending)
            assertEquals(prompt, pending!!.prompt)

            e.vm.onHostKeyDecision(pending.id, HostKeyDecision.TRUST)

            assertEquals(HostKeyDecision.TRUST, result.await())
            assertNull(e.vm.hostKeyPrompt.value)
        } finally {
            e.close()
        }
    }

    @Test
    fun detachedUiFailsClosedWithoutPrompt() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val e = env(d)
        try {
            e.vm.setHostKeyUiAttached(true)
            e.vm.setHostKeyUiAttached(false)

            assertEquals(HostKeyDecision.UNAVAILABLE, e.coordinator.confirm(prompt))
            assertNull(e.vm.hostKeyPrompt.value)
        } finally {
            e.close()
        }
    }

    @Test
    fun knownHostsDialogToggleAndDelete() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val e = env(d)
        val host = KnownHost("h", 22, "ssh-ed25519", "SHA256:abc", 1L)
        e.store.replaceAll(host)
        try {
            e.vm.onKnownHostsClick()
            assertTrue(e.vm.uiState.value.knownHostsOpen)
            assertEquals(listOf(host), e.vm.knownHosts.first())

            e.vm.onKnownHostDelete(host)
            advanceUntilIdle()

            assertTrue(e.store.rows.isEmpty())
            assertEquals(emptyList<KnownHost>(), e.vm.knownHosts.first())
            e.vm.onKnownHostsDismiss()
            assertFalse(e.vm.uiState.value.knownHostsOpen)
        } finally {
            e.close()
        }
    }
}
