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
import kotlinx.coroutines.launch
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
        private val gate: CompletableDeferred<Unit>?,
        private val countAll: Boolean = false,
        private val supports: Boolean = true
    ) : VfsProvider {
        val countCalls = mutableListOf<String>()
        override val supportsChildCounts: Boolean get() = supports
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
            return if (countAll || path.endsWith("/A")) 2 to 3 else null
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

    @Test
    fun throttleLimitsSyncCountVersusAlwaysSyncingClock() = runTest {
        suspend fun emissions(clock: () -> Long): Int {
            val d = StandardTestDispatcher(testScheduler)
            val dirs = (0 until 200).map { dir("d%03d".format(it)) }
            val gate = CompletableDeferred<Unit>()
            val p = CountingProvider(mapOf(root to dirs), gate, countAll = true)
            val vm = TestEnv(backgroundScope, d, p)
            try {
                vm.childCountClockMs = clock
                vm.onPermissionChanged(true)
                advanceUntilIdle() // listing tampil, hitungan tertahan di gate
                var n = 0
                val c = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                    vm.uiState.collect { n++ }
                }
                val base = n
                gate.complete(Unit)
                advanceUntilIdle()
                c.cancel()
                assertTrue(vm.uiState.value.leftPane.nodes.filter { it.depth == 1 }.all { it.file.childDirCount == 2 })
                return n - base
            } finally {
                vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
        var tick = 0L
        val throttled = emissions { 0L }
        val unthrottled = emissions { tick += 1_000L; tick }
        assertTrue("throttle: $throttled emisi vs tanpa throttle: $unthrottled", throttled * 2 < unthrottled)
    }

    @Test
    fun providerWithoutChildCountSupportSchedulesNoCountingAtAll() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = CountingProvider(mapOf(root to listOf(dir("A"), dir("B"))), gate = null, countAll = true, supports = false)
        val vm = TestEnv(backgroundScope, d, p)
        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            assertTrue("tak ada panggilan countChildren sama sekali", p.countCalls.isEmpty())
            assertEquals(2, vm.uiState.value.leftPane.nodes.count { it.depth == 1 })
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun countsInterruptedByCollapseAreResumedOnReExpandWithoutReload() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val dirs = (0 until 70).map { dir("d%02d".format(it)) } // 3 batch
        val gate = CompletableDeferred<Unit>()
        val p = CountingProvider(mapOf(root to dirs), gate, countAll = true)
        val vm = TestEnv(backgroundScope, d, p)
        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            val rootNode = vm.uiState.value.leftPane.nodes.first { it.depth == 0 }
            vm.onNodeClick(PaneId.LEFT, rootNode) // collapse (fokus ke root)
            // pindahkan fokus ke tempat lain: root = collapsed + tidak fokus -> job hitungan berhenti di batch berikut
            vm.onBreadcrumbClick(PaneId.LEFT, com.wantox86.kangfilex.presentation.model.BreadcrumbSegment("x", "$root/d00"))
            advanceUntilIdle()
            gate.complete(Unit)
            advanceUntilIdle()
            val callsBefore = p.countCalls.size

            // expand ulang dari cache (tanpa reload): sisa hitungan harus dilanjutkan, bukan placeholder selamanya
            val rootAgain = vm.uiState.value.leftPane.nodes.first { it.depth == 0 }
            vm.onNodeClick(PaneId.LEFT, rootAgain)
            advanceUntilIdle()
            assertTrue("expand ulang melanjutkan hitungan", p.countCalls.size > callsBefore)
            val after = vm.uiState.value.leftPane.nodes.filter { it.depth == 1 && it.file.name.startsWith("d") }
            assertEquals(70, after.size)
            assertTrue("semua terhitung setelah expand ulang", after.all { it.file.childDirCount == 2 })
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
