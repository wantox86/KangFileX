package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.open.OpenLaunchResult
import com.wantox86.kangfilex.domain.open.OpenPlanner
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.model.OpenFileUiState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** KF-37: tap file membuka aplikasi lain; remote diunduh ke cache dulu. */
@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelOpenFileTest {

    @get:Rule val tmp = TemporaryFolder()

    private class Prov(
        override val providerId: String,
        private val tree: Map<String, List<VfsFile>>,
        private val content: ByteArray = ByteArray(0),
        private val gate: CompletableDeferred<Unit>? = null,
        private val failOpen: Boolean = false,
        private val failAfterGate: Boolean = false,
        private val gates: Map<String, CompletableDeferred<Unit>> = emptyMap()
    ) : VfsProvider {
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(tree[path].orEmpty())
        override suspend fun openInputStream(path: String): InputStream {
            if (failOpen) throw java.io.IOException("boom")
            if (failAfterGate && gates[path] != null) {
                // Tidak cancellable: meniru read blocking yang baru gagal (IOException) SETELAH job dibatalkan.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gates.getValue(path).await() }
                throw java.io.IOException("socket closed")
            }
            (gates[path] ?: gate)?.await()
            return ByteArrayInputStream(content)
        }
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    private fun env(
        d: kotlinx.coroutines.CoroutineDispatcher,
        local: Prov,
        registry: VfsProviderRegistry? = null,
        cache: OpenCache?,
        root: String,
        largeThreshold: Long = OpenPlanner.LARGE_FILE_BYTES
    ): DualPaneViewModel {
        val vol = StorageVolumeInfo("v", "Internal", root, 100L, 10L, 90L)
        val volumes = object : StorageVolumeProvider { override fun getVolumes() = listOf(vol) }
        return DualPaneViewModel(
            vfsProvider = local,
            storageVolumeProvider = volumes,
            transferQueueManager = TransferQueueManager(vfsProvider = local, scope = CoroutineScope(SupervisorJob() + d), ioDispatcher = d),
            startTransferService = {},
            mainDispatcher = d,
            ioDispatcher = d,
            providerRegistry = registry,
            openCache = cache,
            primaryStorageRoot = root,
            mimeLookup = { if (it == "pdf") "application/pdf" else null },
            largeFileThreshold = largeThreshold
        )
    }

    private fun node(file: VfsFile) = TreeNodeUiState(
        id = "${file.providerId}:${file.path}", file = file, depth = 1, isExpanded = false, isSelected = false
    )

    /** KF-38: Cancel tepat setelah folder cache dibuat (sebelum hasil withContext diterima) tidak membocorkannya. */
    @Test fun cancelRightAfterCacheTargetCreatedLeavesNoFolder() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val io = StandardTestDispatcher(testScheduler)
        val root = tmp.newFolder("st").path
        val cacheRoot = tmp.newFolder("open")
        val f = VfsFile("a.pdf", "/r/a.pdf", false, 5L, 0L, "local")
        var vm: DualPaneViewModel? = null
        var cancelled = false
        // Clock dipanggil di purgeStale saja; pembatalan dipicu dari dispatcher IO tepat setelah newTarget.
        val cancellingIo = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                io.dispatch(context, Runnable {
                    block.run()
                    if (!cancelled && cacheRoot.list()!!.isNotEmpty()) {
                        cancelled = true
                        vm!!.onOpenDownloadCancel()
                    }
                })
            }
        }
        val vol = StorageVolumeInfo("v", "Internal", root, 100L, 10L, 90L)
        val local = Prov("local", mapOf(root to listOf(f)))
        val model = DualPaneViewModel(
            vfsProvider = local,
            storageVolumeProvider = object : StorageVolumeProvider { override fun getVolumes() = listOf(vol) },
            transferQueueManager = TransferQueueManager(vfsProvider = local, scope = CoroutineScope(SupervisorJob() + d), ioDispatcher = d),
            startTransferService = {},
            mainDispatcher = d,
            ioDispatcher = cancellingIo,
            openCache = OpenCache(cacheRoot),
            primaryStorageRoot = root
        )
        vm = model
        try {
            model.onPermissionChanged(true); advanceUntilIdle()
            model.onNodeClick(PaneId.LEFT, model.uiState.value.leftPane.nodes.first { it.file.name == "a.pdf" })
            advanceUntilIdle()
            assertTrue("skenario harus terpicu", cancelled)
            assertEquals(0, cacheRoot.list()!!.size)
            assertNull(model.uiState.value.openFile)
        } finally { model.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun localTapSetsPendingLaunchWithMimeAndNoDialog() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val root = tmp.newFolder("st").path
        val f = VfsFile("a.pdf", "$root/a.pdf", false, 5L, 0L, "local")
        val vm = env(d, Prov("local", mapOf(root to listOf(f))), cache = OpenCache(tmp.newFolder("open")), root = root)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, vm.uiState.value.leftPane.nodes.first { it.file.name == "a.pdf" })
            advanceUntilIdle()
            val p = vm.uiState.value.pendingLaunch
            assertNotNull(p)
            assertEquals("application/pdf", p!!.mime)
            assertEquals(f.path, p.path)
            assertNull(vm.uiState.value.openFile)
            vm.onOpenLaunchResult(p, OpenLaunchResult.NO_APP)
            assertTrue(vm.uiState.value.openFile is OpenFileUiState.NoApp)
            assertNull(vm.uiState.value.pendingLaunch)
            vm.onOpenDialogDismiss()
            assertNull(vm.uiState.value.openFile)
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun tapInSelectionModeDoesNotOpen() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val root = tmp.newFolder("st").path
        val f = VfsFile("a.pdf", "$root/a.pdf", false, 5L, 0L, "local")
        val g = VfsFile("b.pdf", "$root/b.pdf", false, 5L, 0L, "local")
        val vm = env(d, Prov("local", mapOf(root to listOf(f, g))), cache = null, root = root)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            val nodes = vm.uiState.value.leftPane.nodes
            vm.onNodeCheckboxToggle(PaneId.LEFT, nodes.first { it.file.name == "b.pdf" }.id)
            advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, vm.uiState.value.leftPane.nodes.first { it.file.name == "a.pdf" })
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingLaunch)
            assertNull(vm.uiState.value.openFile)
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    private suspend fun remoteSetup(
        d: kotlinx.coroutines.CoroutineDispatcher,
        remote: Prov,
        size: Long,
        cacheDir: File,
        largeThreshold: Long = OpenPlanner.LARGE_FILE_BYTES
    ): Pair<DualPaneViewModel, VfsFile> {
        val root = tmp.newFolder("st").path
        val local = Prov("local", emptyMap())
        val registry = VfsProviderRegistry(local)
        registry.register(remote)
        val vm = env(d, local, registry, OpenCache(cacheDir), root, largeThreshold)
        return vm to VfsFile("clip.pdf", "/share/clip.pdf", false, size, 0L, remote.providerId)
    }

    @Test fun remoteDownloadsToCacheThenLaunches() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val data = ByteArray(200_000) { it.toByte() }
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), data), data.size.toLong(), cacheDir)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            val p = vm.uiState.value.pendingLaunch
            assertNotNull(p)
            assertTrue(p!!.path.startsWith(cacheDir.path))
            assertEquals("clip.pdf", File(p.path).name)
            assertEquals(data.size.toLong(), File(p.path).length())
            assertNull(vm.uiState.value.openFile)
            assertTrue(cacheDir.walkTopDown().none { it.name.endsWith(".part") })
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun cancelDuringDownloadCleansUpAndNeverLaunches() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val gate = CompletableDeferred<Unit>()
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), ByteArray(10), gate), 10L, cacheDir)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            assertTrue(vm.uiState.value.openFile is OpenFileUiState.Downloading)
            vm.onOpenDownloadCancel(); advanceUntilIdle()
            gate.complete(Unit); advanceUntilIdle()
            assertNull(vm.uiState.value.openFile)
            assertNull(vm.uiState.value.pendingLaunch)
            assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun largeRemoteAsksConfirmationFirst() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), ByteArray(3)), 3L, cacheDir, largeThreshold = 2L)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            assertTrue(vm.uiState.value.openFile is OpenFileUiState.ConfirmLarge)
            assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
            vm.onOpenDialogDismiss()
            assertNull(vm.uiState.value.openFile)
            assertNull(vm.uiState.value.pendingLaunch)
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            vm.onOpenLargeConfirm(); advanceUntilIdle()
            assertNotNull(vm.uiState.value.pendingLaunch)
            assertNull(vm.uiState.value.openFile)
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun downloadFailureShowsNoLeftoverAndNoLaunch() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), failOpen = true), 10L, cacheDir)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            assertNull(vm.uiState.value.openFile)
            assertNull(vm.uiState.value.pendingLaunch)
            assertFalse(cacheDir.listFiles().orEmpty().isNotEmpty())
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun truncatedDownloadWithoutExceptionIsFailureAndCleansCache() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        // stream hanya 5 byte padahal listing bilang 100
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), ByteArray(5)), 100L, cacheDir)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            assertNull(vm.uiState.value.pendingLaunch)
            assertNull(vm.uiState.value.openFile)
            assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun unknownSizeIsAccepted() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val (vm, file) = remoteSetup(d, Prov("smb1", emptyMap(), ByteArray(7)), -1L, cacheDir)
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(file)); advanceUntilIdle()
            assertNotNull(vm.uiState.value.pendingLaunch)
        } finally { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test fun cancelledOldJobFailingLaterDoesNotResetNewDownloadDialog() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val cacheDir = tmp.newFolder("open")
        val g1 = CompletableDeferred<Unit>()
        val g2 = CompletableDeferred<Unit>()
        val root = tmp.newFolder("st").path
        val local = Prov("local", emptyMap())
        val remote = Prov("smb1", emptyMap(), ByteArray(10), failAfterGate = true,
            gates = mapOf("/share/one.pdf" to g1, "/share/two.pdf" to g2))
        val registry = VfsProviderRegistry(local).also { it.register(remote) }
        val vm = env(d, local, registry, OpenCache(cacheDir), root)
        val f1 = VfsFile("one.pdf", "/share/one.pdf", false, 10L, 0L, "smb1")
        val f2 = VfsFile("two.pdf", "/share/two.pdf", false, 10L, 0L, "smb1")
        try {
            vm.onPermissionChanged(true); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(f1)); advanceUntilIdle()
            vm.onOpenDownloadCancel(); advanceUntilIdle()
            vm.onNodeClick(PaneId.LEFT, node(f2)); advanceUntilIdle()
            assertEquals("two.pdf", (vm.uiState.value.openFile as OpenFileUiState.Downloading).fileName)
            g1.complete(Unit); advanceUntilIdle() // job lama gagal belakangan
            val st = vm.uiState.value.openFile
            assertTrue("dialog unduhan baru tidak boleh ke-reset: $st", st is OpenFileUiState.Downloading)
            assertEquals("two.pdf", (st as OpenFileUiState.Downloading).fileName)
        } finally { g2.complete(Unit); vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }
}
