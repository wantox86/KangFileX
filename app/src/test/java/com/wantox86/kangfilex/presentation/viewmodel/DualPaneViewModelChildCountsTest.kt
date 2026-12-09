package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.presentation.model.PaneId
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/** KF-31: hitungan anak subfolder dimuat lazy; listing awal tampil tanpa menunggu. */
@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelChildCountsTest {

    private val volume = StorageVolumeInfo("v", "Internal Storage", "/storage/emulated/0", 100L, 10L, 90L)
    private val root = volume.rootPath

    private class CountingProvider(
        private val tree: Map<String, List<VfsFile>>,
        private val gate: CompletableDeferred<Unit>?
    ) : VfsProvider {
        val countCalls = mutableListOf<String>()
        override val providerId = "local"
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(tree[path].orEmpty())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
        override suspend fun countChildren(path: String): Pair<Int, Int>? {
            countCalls += path
            gate?.await()
            return if (path.endsWith("/A")) 2 to 3 else null
        }
    }

    private fun dir(n: String, symlink: Boolean = false) = VfsFile(n, "$root/$n", true, 0L, 0L, "local", isSymlink = symlink)

    private fun TestEnv(scope: CoroutineScope, d: kotlinx.coroutines.CoroutineDispatcher, p: CountingProvider): DualPaneViewModel {
        val volumes = object : StorageVolumeProvider {
            override fun getVolumes() = listOf(volume)
        }
        val qs = CoroutineScope(SupervisorJob() + d)
        return DualPaneViewModel(
            vfsProvider = p,
            storageVolumeProvider = volumes,
            transferQueueManager = TransferQueueManager(vfsProvider = p, scope = qs, ioDispatcher = d),
            startTransferService = {},
            mainDispatcher = d,
            ioDispatcher = d
        )
    }

    @Test
    fun listingShowsImmediatelyAndCountsArriveLaterSkippingSymlinks() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val p = CountingProvider(mapOf(root to listOf(dir("A"), dir("B"), dir("L", symlink = true))), gate)
        val vm = TestEnv(backgroundScope, d, p)
        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // hitungan masih tertahan, tapi listing sudah tampil dengan placeholder aman (null)
            val before = vm.uiState.value.leftPane.nodes.filter { it.depth == 1 }
            assertEquals(listOf("A", "B", "L"), before.map { it.file.name })
            assertTrue(before.all { it.file.childDirCount == null })

            gate.complete(Unit)
            advanceUntilIdle()

            val after = vm.uiState.value.leftPane.nodes.filter { it.depth == 1 }.associateBy { it.file.name }
            assertEquals(2, after.getValue("A").file.childDirCount)
            assertEquals(3, after.getValue("A").file.childFileCount)
            assertNull("provider mengembalikan null -> tetap placeholder", after.getValue("B").file.childDirCount)
            assertTrue("symlink tidak pernah dihitung", p.countCalls.none { it.endsWith("/L") })
            assertEquals(PaneId.LEFT, vm.uiState.value.activePane)
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
