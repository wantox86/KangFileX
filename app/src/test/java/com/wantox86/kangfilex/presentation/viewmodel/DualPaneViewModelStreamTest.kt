package com.wantox86.kangfilex.presentation.viewmodel

import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.open.OpenLaunchResult
import com.wantox86.kangfilex.domain.stream.StreamGateway
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.presentation.model.OpenFileUiState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/** KF-46: video server bisa diputar langsung; jalur unduh tetap jadi cadangan. */
@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelStreamTest {

    @get:Rule val tmp = TemporaryFolder()

    private class Local : VfsProvider {
        override val providerId = "local"
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(emptyList<VfsFile>())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(3))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream =
            throw UnsupportedOperationException()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    private class Gateway(override val alwaysStream: MutableStateFlow<Boolean> = MutableStateFlow(false)) :
        StreamGateway {
        var fail: Exception? = null
        var prepared = 0
        val discarded = ArrayList<String>()
        var afterPrepare: () -> Unit = {}

        override fun setAlwaysStream(value: Boolean) {
            alwaysStream.value = value
        }

        override fun canStream(file: VfsFile) = file.name.endsWith(".mp4")

        override fun prepare(file: VfsFile, mime: String): String {
            prepared++
            fail?.let { throw it }
            afterPrepare()
            return "content://s/$prepared"
        }

        override fun discard(uri: String) {
            discarded.add(uri)
        }
    }

    private val video = VfsFile("a.mp4", "/a.mp4", false, 500L * 1024 * 1024, 0L, "local")
    private val gateway = Gateway()
    private val messages = ArrayList<String>()

    private fun TestScope.model(io: CoroutineDispatcher? = null): DualPaneViewModel {
        val d = StandardTestDispatcher(testScheduler)
        val local = Local()
        val vm = DualPaneViewModel(
            vfsProvider = local,
            storageVolumeProvider = object : StorageVolumeProvider {
                override fun getVolumes() = emptyList<StorageVolumeInfo>()
            },
            transferQueueManager = TransferQueueManager(
                vfsProvider = local, scope = CoroutineScope(SupervisorJob() + d), ioDispatcher = d
            ),
            mainDispatcher = d,
            ioDispatcher = io ?: d,
            openCache = OpenCache(tmp.newFolder("open")),
            streamGateway = gateway
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.events.collect { if (it is UiEvent.ShowSnackbar) messages.add(it.message) }
        }
        return vm
    }

    private fun DualPaneViewModel.tap(file: VfsFile = video) = onNodeClick(
        PaneId.LEFT,
        TreeNodeUiState(id = "x", file = file, depth = 1, isExpanded = false, isSelected = false)
    )

    @Test
    fun tapAsksThenStreams() = runTest {
        val vm = model()
        vm.tap()
        assertEquals(OpenFileUiState.ChooseStream(video), vm.uiState.value.openFile)
        vm.onOpenStream(false)
        assertTrue(vm.uiState.value.openFile is OpenFileUiState.PreparingStream)
        advanceUntilIdle()
        assertNull(vm.uiState.value.openFile)
        assertEquals("content://s/1", vm.uiState.value.pendingLaunch?.stream?.uri)
        assertEquals(false, gateway.alwaysStream.value)
    }

    @Test
    fun alwaysStreamSkipsDialogUntilReset() = runTest {
        val vm = model()
        vm.tap()
        vm.onOpenStream(true)
        advanceUntilIdle()
        vm.onOpenLaunchResult(vm.uiState.value.pendingLaunch!!, OpenLaunchResult.LAUNCHED)
        vm.tap()
        advanceUntilIdle()
        assertEquals("content://s/2", vm.uiState.value.pendingLaunch?.stream?.uri)
        vm.onOpenLaunchResult(vm.uiState.value.pendingLaunch!!, OpenLaunchResult.LAUNCHED)
        vm.setAlwaysStream(false)
        vm.tap()
        assertEquals(OpenFileUiState.ChooseStream(video), vm.uiState.value.openFile)
    }

    @Test
    fun downloadFirstUsesCopyPath() = runTest {
        val vm = model()
        vm.tap(video.copy(size = 3))
        vm.onOpenStreamDownload()
        advanceUntilIdle()
        assertNull(vm.uiState.value.pendingLaunch?.stream)
        assertTrue(vm.uiState.value.pendingLaunch!!.path.endsWith("a.mp4"))
        assertEquals(0, gateway.prepared)
    }

    @Test
    fun noPlayerRevokesTokenAndFallsBackToDownload() = runTest {
        val vm = model()
        vm.tap()
        vm.onOpenStream(false)
        advanceUntilIdle()
        vm.onOpenLaunchResult(vm.uiState.value.pendingLaunch!!, OpenLaunchResult.NO_APP)
        assertEquals(listOf("content://s/1"), gateway.discarded)
        // File besar tetap dikonfirmasi sebelum diunduh.
        assertEquals(OpenFileUiState.ConfirmLarge(video), vm.uiState.value.openFile)
        assertNull(vm.uiState.value.pendingLaunch)
    }

    @Test
    fun prepareErrorShowsAppMessageOnly() = runTest {
        val vm = model()
        gateway.fail = VfsConnectionException(ConnectionErrorKind.AUTH_FAILED, "Login gagal, cek username dan password")
        vm.tap()
        vm.onOpenStream(false)
        advanceUntilIdle()
        assertNull(vm.uiState.value.openFile)
        assertNull(vm.uiState.value.pendingLaunch)
        gateway.fail = RuntimeException("smb://rahasia/host")
        vm.tap()
        vm.onOpenStream(false)
        advanceUntilIdle()
        assertEquals(
            listOf(
                "Gagal memutar a.mp4: Login gagal, cek username dan password",
                "Gagal memutar a.mp4: file tidak bisa dibaca dari server"
            ),
            messages
        )
    }

    @Test
    fun cancelWhilePreparingDiscardsLateToken() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val vm = model(io)
        gateway.afterPrepare = { vm.onOpenDownloadCancel() }
        vm.tap()
        vm.onOpenStream(false)
        advanceUntilIdle()
        assertNull(vm.uiState.value.openFile)
        assertNull(vm.uiState.value.pendingLaunch)
        assertEquals(listOf("content://s/1"), gateway.discarded)
    }
}
